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
#include <sys/socket.h>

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
  BOOL enabled;
  BOOL observing;
  dispatch_source_t readSource;
  dispatch_queue_t ioQueue;
  NSUInteger connectionGeneration;
  NSData *lastPacket;
}
+ (instancetype)shared;
- (void)start;
- (void)publish;
- (void)requestSnapshotForGeneration:(NSUInteger)generation;
- (void)handleControlByte:(char)value generation:(NSUInteger)generation;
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

- (NSUInteger)currentGeneration {
  @synchronized (self) {
    return connectionGeneration;
  }
}

- (NSUInteger)bumpGeneration {
  @synchronized (self) {
    return ++connectionGeneration;
  }
}

- (instancetype)init {
  self = [super init];
  if (self) {
    fd = -1;
    enabled = NO;
    observing = NO;
    connectionGeneration = 0;
    ioQueue = dispatch_queue_create("dev.idroid.nowplaying.io", DISPATCH_QUEUE_SERIAL);
  }
  return self;
}

- (void)start {
  NSThread *thread = [[[NSThread alloc] initWithTarget:self
                                              selector:@selector(run)
                                                object:nil] autorelease];
  thread.name = @"idroid-nowplaying";
  [thread start];
}

- (void)run {
  @autoreleasepool {
    [self scheduleRetry];
    [[NSRunLoop currentRunLoop] run];
  }
}

- (void)scheduleRetry {
  dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(5 * NSEC_PER_SEC)), ioQueue, ^{
    [self openConnectionOnIO];
  });
}

- (void)connect {
  dispatch_async(ioQueue, ^{
    [self openConnectionOnIO];
  });
}

- (void)openConnectionOnIO {
  if (fd >= 0) return;
  // The relay is bidirectional: the host sends '1' when an Android consumer connects and
  // '0' when it disconnects. O_RDWR is valid for the kernel's socketpair-backed device.
  int opened = open(ID_NP_DEVICE, O_RDWR | O_NONBLOCK | O_CLOEXEC);
  if (opened < 0) {
    [self scheduleRetry];
    return;
  }

  NSUInteger generation = [self bumpGeneration];
  fd = opened;
  dispatch_source_t source = dispatch_source_create(DISPATCH_SOURCE_TYPE_READ, (uintptr_t)opened, 0,
                                                    ioQueue);
  if (!source) {
    if (opened >= 0) close(opened);
    fd = -1;
    [self scheduleRetry];
    return;
  }
  readSource = source;
  dispatch_source_set_event_handler(source, ^{
    [self readControlFd:opened generation:generation];
  });
  dispatch_source_set_cancel_handler(source, ^{
    // The cancel handler runs on ioQueue after queued read events, so an in-flight read cannot
    // touch a descriptor that has already been closed or reused.
    if (opened >= 0) close(opened);
  });
  dispatch_resume(source);
}

- (void)closeFd {
  dispatch_async(ioQueue, ^{
    [self closeConnectionOnIO];
  });
}

- (void)closeConnectionOnIO {
  int oldFd = fd;
  fd = -1;
  [self bumpGeneration];
  [lastPacket release];
  lastPacket = nil;
  dispatch_source_t source = readSource;
  readSource = nil;
  if (source) {
    dispatch_source_cancel(source);
    dispatch_release(source);
  } else if (oldFd >= 0) {
    close(oldFd);
  }
}

- (void)readControlFd:(int)readFd generation:(NSUInteger)generation {
  if (fd != readFd || [self currentGeneration] != generation) return;
  char bytes[64];
  while (fd == readFd) {
    ssize_t n = read(readFd, bytes, sizeof(bytes));
    if (n > 0) {
      for (ssize_t i = 0; i < n; ++i)
        [self handleControlByte:bytes[i] generation:generation];
      continue;
    }
    if (n < 0 && (errno == EAGAIN || errno == EWOULDBLOCK)) return;
    dispatch_async(dispatch_get_main_queue(), ^{
      if (generation == [self currentGeneration]) [self handleDisconnect];
    });
    return;
  }
}

- (void)handleDisconnect {
  enabled = NO;
  [self setObserving:NO];
  [self closeFd];
  [self scheduleRetry];
}

- (void)handleControlByte:(char)value generation:(NSUInteger)generation {
  if (value == '1') {
    dispatch_async(dispatch_get_main_queue(), ^{
      if (generation != [self currentGeneration]) return;
      enabled = YES;
      [self setObserving:YES];
      [self requestSnapshotForGeneration:generation];
    });
  } else if (value == '0') {
    dispatch_async(dispatch_get_main_queue(), ^{
      if (generation != [self currentGeneration]) return;
      enabled = NO;
      [self setObserving:NO];
      [self publishCleared];
    });
  }
}

- (void)setObserving:(BOOL)shouldObserve {
  if (observing == shouldObserve) return;
  MPMusicPlayerController *player = [MPMusicPlayerController systemMusicPlayer];
  NSNotificationCenter *center = [NSNotificationCenter defaultCenter];
  if (shouldObserve) {
    [center addObserver:self
               selector:@selector(publish)
                   name:MPMusicPlayerControllerNowPlayingItemDidChangeNotification
                 object:player];
    [center addObserver:self
               selector:@selector(publish)
                   name:MPMusicPlayerControllerPlaybackStateDidChangeNotification
                 object:player];
    [player beginGeneratingPlaybackNotifications];
    observing = YES;
  } else {
    [center removeObserver:self
                      name:MPMusicPlayerControllerNowPlayingItemDidChangeNotification
                    object:player];
    [center removeObserver:self
                      name:MPMusicPlayerControllerPlaybackStateDidChangeNotification
                    object:player];
    if (observing) [player endGeneratingPlaybackNotifications];
    observing = NO;
  }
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

- (NSData *)packetWithKnown:(BOOL)known
                      title:(NSString *)title
                     artist:(NSString *)artist
                      album:(NSString *)album
                    artwork:(MPMediaItemArtwork *)artwork
                    playing:(BOOL)playing {
  uint32_t titleLen = 0, artistLen = 0, albumLen = 0, artLen = 0;
  NSData *titleData = limited_utf8(title, ID_NP_MAX_TEXT, &titleLen);
  NSData *artistData = limited_utf8(artist, ID_NP_MAX_TEXT, &artistLen);
  NSData *albumData = limited_utf8(album, ID_NP_MAX_TEXT, &albumLen);
  NSData *art = [NSData data];

  if (known && artwork) {
    UIImage *image = [artwork imageWithSize:CGSizeMake(160, 160)];
    if (image) {
      NSData *jpeg = UIImageJPEGRepresentation(image, 0.72);
      if (jpeg.length <= ID_NP_MAX_ART) art = jpeg;
    }
  }
  artLen = (uint32_t)art.length;

  uint32_t flags = known ? 1u : 0u;
  if (known && playing) flags |= 2u;

  struct id_np_header header;
  header.magic = ID_NP_MAGIC;
  header.total = (uint32_t)(sizeof(header) + titleData.length + artistData.length +
                            albumData.length + art.length);
  header.flags = flags;
  header.title_len = titleLen;
  header.artist_len = artistLen;
  header.album_len = albumLen;
  header.art_len = artLen;

  NSMutableData *packet = [NSMutableData dataWithCapacity:header.total];
  [packet appendBytes:&header length:sizeof(header)];
  [packet appendData:titleData];
  [packet appendData:artistData];
  [packet appendData:albumData];
  [packet appendData:art];
  return packet;
}

- (void)enqueuePacket:(NSData *)packet {
  if (!packet) return;
  NSUInteger generation = [self currentGeneration];
  dispatch_async(ioQueue, ^{
    [self writePacket:packet generation:generation];
  });
}

- (void)writePacket:(NSData *)packet generation:(NSUInteger)generation {
  if (generation != [self currentGeneration] || fd < 0 ||
      [packet isEqualToData:lastPacket]) return;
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
      // EAGAIN/EPIPE: the kernel relay is absent or slow. Tear this generation down on the
      // serial IO queue and reconnect; never block iOS's media notification thread.
      [self closeConnectionOnIO];
      dispatch_async(dispatch_get_main_queue(), ^{
        enabled = NO;
        [self setObserving:NO];
      });
      [self scheduleRetry];
      return;
    }
  }
  [lastPacket release];
  lastPacket = [packet copy];
}

- (void)requestSnapshotForGeneration:(NSUInteger)generation {
  // The kernel can replace an Android consumer on the same guest fd without a close/open or
  // a '0' transition. Serialize cache invalidation with writes, then rebuild the complete
  // snapshot so an unchanged track is still delivered to the newly subscribed consumer.
  dispatch_async(ioQueue, ^{
    if (generation != [self currentGeneration]) return;
    [lastPacket release];
    lastPacket = nil;
    dispatch_async(dispatch_get_main_queue(), ^{
      if (generation == [self currentGeneration] && enabled && observing) [self publish];
    });
  });
}

- (void)publish {
  if (!enabled || !observing) return;
  @autoreleasepool {
    NSString *title = nil;
    NSString *artist = nil;
    NSString *album = nil;
    MPMediaItemArtwork *artwork = nil;
    BOOL playing = NO;

    // MPNowPlayingInfoCenter is public. On iOS it normally exposes this process's own
    // Now Playing dictionary rather than another app's, but reading it is harmless and can
    // help when the audio process itself is the registered Now Playing source.
    NSDictionary *nowPlaying = [MPNowPlayingInfoCenter defaultCenter].nowPlayingInfo;
    NSNumber *rate = nowPlaying[MPNowPlayingInfoPropertyPlaybackRate];
    NSString *centerTitle = nowPlaying[MPMediaItemPropertyTitle];
    if (centerTitle.length > 0 && rate.doubleValue > 0.0) {
      title = centerTitle;
      artist = nowPlaying[MPMediaItemPropertyArtist];
      album = nowPlaying[MPMediaItemPropertyAlbumTitle];
      artwork = nowPlaying[MPMediaItemPropertyArtwork];
      playing = YES;
    } else {
      MPMusicPlayerController *player = [MPMusicPlayerController systemMusicPlayer];
      MPMediaItem *item = player.nowPlayingItem;
      // MPMusicPlaybackState describes the system Music player only. When it is not actively
      // playing, a third-party app may be the active source and iOS gives us no public source
      // attribution. Clear stale metadata instead of labelling that unknown source paused;
      // Android then offers the generic PLAY_PAUSE transport key.
      if (item && player.playbackState == MPMusicPlaybackStatePlaying) {
        title = [item valueForProperty:MPMediaItemPropertyTitle];
        artist = [item valueForProperty:MPMediaItemPropertyArtist];
        album = [item valueForProperty:MPMediaItemPropertyAlbumTitle];
        artwork = [item valueForProperty:MPMediaItemPropertyArtwork];
        playing = YES;
      }
    }

    BOOL known = title.length > 0;
    NSData *packet = [self packetWithKnown:known
                                     title:title
                                    artist:artist
                                     album:album
                                   artwork:artwork
                                   playing:playing];
    [self enqueuePacket:packet];
  }
}

- (void)publishCleared {
  @autoreleasepool {
    NSData *packet = [self packetWithKnown:NO
                                     title:nil
                                    artist:nil
                                     album:nil
                                   artwork:nil
                                   playing:NO];
    [self enqueuePacket:packet];
  }
}

@end

__attribute__((constructor)) static void idroid_nowplaying_start(void) {
  [[IDNowPlayingReporter shared] start];
}

#endif  // TARGET_OS_IPHONE
