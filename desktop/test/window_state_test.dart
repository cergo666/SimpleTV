import 'dart:async';

import 'package:flutter_test/flutter_test.dart';
import 'package:simpletv/data/models/channel.dart';
import 'package:simpletv/data/services/player_service.dart';
import 'package:simpletv/ui/view_models/player_view_model.dart';

class _FakePlayerService extends PlayerService {
  final _states = StreamController<PlaybackInfo>.broadcast();

  @override
  bool get isInitialized => true;

  @override
  Stream<PlaybackInfo> get stateStream => _states.stream;

  @override
  Future<void> play(
    Channel channel, {
    required int attemptId,
    int variantIndex = 0,
    Programme? archive,
    String? defaultUserAgent,
  }) async {}

  @override
  void dispose() => _states.close();
}

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();
  test('toggleFullscreen keeps the flag when the window request fails', () async {
    final vm = PlayerViewModel(playerService: _FakePlayerService());
    addTearDown(vm.dispose);
    // No window_manager plugin in tests: setFullScreen throws, so the
    // flag must not flip ahead of the actual window state.
    await vm.toggleFullscreen();
    expect(vm.isFullscreen, isFalse);
  });
}
