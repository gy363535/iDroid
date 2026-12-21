// SPDX-License-Identifier: GPL-3.0-or-later

// Public Now Playing bridge for the Android host.
//
// This deliberately uses only MPMusicPlayerController's system music player and its public
// MPMediaItem metadata. It does not inspect, hook or read third-party music applications.
// Apps other than the system music player therefore contribute transport control only; the
// Android widget shows its documented placeholder state.

#import <TargetConditionals.h>

#if TARGET_OS_IPHONE

#import <MediaPlayer/MediaPlayer.h>
#import <UIKit/UIKit.h>

#include <errno.h>
#include <fcntl.h>
#include <stdint.h>
#include <string.h>
#include <unistd.h>

#define ID_NP_DEVICE "/dev/idroid-nowplaying"
#define ID_NP_MAGIC 0x4D4E4449u  // 'IDNM' on the wire, little endian
#define ID_NP_MAX_TEXT 4096u
#define ID_NP_MAX_ART 262144u

struct id_np_header {
  uint32_t magic;
  uint32_t total;
  uint32_t flags;
  uint32_t title_len;
  uint32_t artist_len;
  uint32_t album_len;
  uint32_t art_len;
};

@interface IDNowPlayingReporter : NSObject {
 @public
  int fd;
}
+ (instancetype)shared;
- (void)start;
- (void)publish;
@end

@implementation IDNowPlayingReporter

+ (instancetype)shared {
  static IDNowPlayingReporter *reporter;
  static dispatch_once_t once;
  dispatch_once(&once, ^{
    reporter = [[IDNowPlayingReporter alloc] init];
  });
  return reporter;
}

- (instancetype)init {
  self = [super init];
  if (self) fd = -1;
  return self;
}

- (void)start {
  NSThread *thread = [[NSThread alloc] initWithTarget:self
                                             selector:@selector(run)
                                               object:nil];
  thread.name = @"idroid-nowplaying";
  thread.daemon = YES;
  [thread start];
}

- (void)run {
  @autoreleasepool {
    NSTimer *retry = [NSTimer scheduledTimerWithTimeInterval:5.0
                                                      target:self
                                                    selector:@selector(connectAndPublish)
                                                    userInfo:nil
                                                     repeats:YES];
    [retry fire];
    [[NSRunLoop currentRunLoop] addTimer:retry forMode:NSRunLoopCommonModes];
    [[NSRunLoop currentRunLoop] run];
  }
}

- (void)connectAndPublish {
  if (fd < 0) {
    fd = open(ID_NP_DEVICE, O_WRONLY | O_NONBLOCK | O_CLOEXEC);
    if (fd < 0) return;
  }
  MPMusicPlayerController *player = [MPMusicPlayerController systemMusicPlayer];
  NSNotificationCenter *center = [NSNotificationCenter defaultCenter];
  [center removeObserver:self];
  [center addObserver:self
             selector:@selector(publish)
                 name:MPMusicPlayerControllerNowPlayingItemDidChangeNotification
               object:player];
  [center addObserver:self
             selector:@selector(publish)
                 name:MPMusicPlayerControllerPlaybackStateDidChangeNotification
               object:player];
  [player beginGeneratingPlaybackNotifications];
  [self publish];
}

static NSData *limited_utf8(NSString *value, NSUInteger maxBytes, uint32_t *length) {
  *length = 0;
  if (!value) return [NSData data];
  NSData *data = [value dataUsingEncoding:NSUTF8StringEncoding];
  if (!data) return [NSData data];
  if (data.length > maxBytes) {
    // Avoid cutting in the middle of a multibyte sequence; the host tolerates replacement but
    // a clean prefix is simpler and deterministic.
    NSString *prefix = value;
    while (prefix.length > 0 &&
           [prefix lengthOfBytesUsingEncoding:NSUTF8StringEncoding] > maxBytes) {
      prefix = [prefix substringToIndex:prefix.length - 1];
    }
    data = [prefix dataUsingEncoding:NSUTF8StringEncoding] ?: [NSData data];
  }
  *length = (uint32_t)data.length;
  return data;
}

- (void)publish {
  if (fd < 0) return;
  @autoreleasepool {
    MPMusicPlayerController *player = [MPMusicPlayerController systemMusicPlayer];
    MPMediaItem *item = player.nowPlayingItem;

    uint32_t titleLen = 0, artistLen = 0, albumLen = 0, artLen = 0;
    NSData *title = limited_utf8([item valueForProperty:MPMediaItemPropertyTitle],
                                 ID_NP_MAX_TEXT, &titleLen);
    NSData *artist = limited_utf8([item valueForProperty:MPMediaItemPropertyArtist],
                                ID_NP_MAX_TEXT, &artistLen);
    NSData *album = limited_utf8([item valueForProperty:MPMediaItemPropertyAlbumTitle],
                                ID_NP_MAX_TEXT, &albumLen);

    NSData *art = nil;
    MPMediaItemArtwork *artwork = [item valueForProperty:MPMediaItemPropertyArtwork];
    if (artwork) {
      UIImage *image = [artwork imageWithSize:CGSizeMake(160, 160)];
      if (image) art = UIImageJPEGRepresentation(image, 0.72);
      if (art.length > ID_NP_MAX_ART) art = nil;
    }
    if (!art) art = [NSData data];
    artLen = (uint32_t)art.length;

    uint32_t flags = 1;  // known system-player snapshot
    if (player.playbackState == MPMusicPlaybackStatePlaying) flags |= 2;

    struct id_np_header header;
    header.magic = ID_NP_MAGIC;
    header.total = (uint32_t)(sizeof(header) + title.length + artist.length +
                              album.length + art.length);
    header.flags = flags;
    header.title_len = titleLen;
    header.artist_len = artistLen;
    header.album_len = albumLen;
    header.art_len = artLen;

    NSMutableData *packet = [NSMutableData dataWithCapacity:header.total];
    [packet appendBytes:&header length:sizeof(header)];
    [packet appendData:title];
    [packet appendData:artist];
    [packet appendData:album];
    [packet appendData:art];

    const uint8_t *bytes = packet.bytes;
    NSUInteger remaining = packet.length;
    while (remaining > 0) {
      ssize_t written = write(fd, bytes, remaining);
      if (written > 0) {
        bytes += written;
        remaining -= (NSUInteger)written;
      } else if (written < 0 && errno == EINTR) {
        continue;
      } else {
        // EAGAIN/EPIPE: the kernel relay is absent or slow. Close and reconnect on the timer;
        // never block iOS's media notification thread.
        close(fd);
        fd = -1;
        break;
      }
    }
  }
}

@end

__attribute__((constructor)) static void idroid_nowplaying_start(void) {
  [[IDNowPlayingReporter shared] start];
}

#endif  // TARGET_OS_IPHONE
