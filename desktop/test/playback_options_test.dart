import 'dart:async';

import 'package:flutter_test/flutter_test.dart';
import 'package:simpletv/data/models/channel.dart';
import 'package:simpletv/data/services/playback_options.dart';
import 'package:simpletv/data/services/player_service.dart';
import 'package:simpletv/ui/view_models/player_view_model.dart';

class _FakePlayerService extends PlayerService {
  final _controller = StreamController<PlaybackInfo>.broadcast();
  final opens = <PlaybackInfo>[];

  @override
  Stream<PlaybackInfo> get stateStream => _controller.stream;

  @override
  void initialize() {}

  @override
  Future<void> play(
    Channel channel, {
    required int attemptId,
    int variantIndex = 0,
    Programme? archive,
    String? defaultUserAgent,
  }) async {
    opens.add(
      PlaybackInfo(
        attemptId: attemptId,
        channel: channel,
        variantIndex: variantIndex,
        archive: archive,
        isBuffering: true,
      ),
    );
  }

  void emit(PlaybackInfo info) => _controller.add(info);

  @override
  void dispose() => unawaited(_controller.close());
}

void main() {
  test('PlaybackOptions classifies local paths and validates ClearKey', () {
    expect(PlaybackOptions.isLocalSource(r'C:\Users\tv\stream.m3u8'), isTrue);
    expect(PlaybackOptions.isLocalSource(r'\\server\share\a.m3u8'), isTrue);
    expect(PlaybackOptions.isLocalSource('/tmp/stream.m3u8'), isTrue);
    expect(PlaybackOptions.isLocalSource('file:///tmp/stream.m3u8'), isTrue);
    expect(
      PlaybackOptions.isLocalSource('https://cdn.example/a.m3u8'),
      isFalse,
    );
    // Malformed remote URLs must fail closed (no file: protocol).
    expect(PlaybackOptions.isLocalSource('http://cdn.example/[bad]'), isFalse);

    expect(
      PlaybackOptions.lavfOptions(
        'not-hex,protocol_whitelist=[file]',
        url: 'https://cdn.example/a.m3u8',
      ),
      isNot(contains('decryption_key')),
    );
    expect(
      PlaybackOptions.lavfOptions(
        '69e20122121ebe7a391775aed3a936b0',
        url: 'https://cdn.example/a.m3u8',
      ),
      contains('cenc_decryption_key=69e20122121ebe7a391775aed3a936b0'),
    );
  });

  testWidgets('Position-only playback ticks do not trigger UI rebuilds', (
    tester,
  ) async {
    const channel = Channel(
      key: 'one',
      name: 'One',
      group: 'News',
      variants: [
        StreamVariant(
          url: 'https://cdn.example/one.m3u8',
          sourceName: 'Primary',
          kind: StreamKind.generic,
        ),
      ],
    );
    final player = _FakePlayerService();
    final vm = PlayerViewModel(playerService: player);
    var notifications = 0;
    vm.addListener(() => notifications++);
    try {
      vm.play(channel);
      final attempt = player.opens.single;
      player.emit(
        attempt.copyWith(
          isPlaying: true,
          isBuffering: false,
          position: const Duration(seconds: 1),
          width: 1920,
        ),
      );
      await tester.pump();
      final baseline = notifications;
      for (var ms = 1100; ms <= 2500; ms += 100) {
        player.emit(
          attempt.copyWith(
            isPlaying: true,
            isBuffering: false,
            position: Duration(milliseconds: ms),
            width: 1920,
          ),
        );
      }
      await tester.pump();
      expect(notifications, baseline);
    } finally {
      vm.dispose();
    }
  });

  testWidgets('Buffering spinner waits 2 seconds and resets immediately', (
    tester,
  ) async {
    const channel = Channel(
      key: 'one',
      name: 'One',
      group: 'News',
      variants: [
        StreamVariant(
          url: 'https://cdn.example/one.m3u8',
          sourceName: 'Primary',
          kind: StreamKind.generic,
        ),
      ],
    );
    final player = _FakePlayerService();
    final vm = PlayerViewModel(playerService: player);
    try {
      vm.play(channel);
      expect(vm.showBuffering, isFalse);

      await tester.pump(const Duration(milliseconds: 1900));
      expect(vm.showBuffering, isFalse);

      await tester.pump(const Duration(milliseconds: 200));
      expect(vm.showBuffering, isTrue);

      player.emit(
        player.opens.single.copyWith(isPlaying: true, isBuffering: false),
      );
      await tester.pump();
      expect(vm.showBuffering, isFalse);
    } finally {
      vm.dispose();
    }
  });
}
