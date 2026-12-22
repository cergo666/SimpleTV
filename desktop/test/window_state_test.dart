import 'dart:async';

import 'package:flutter_test/flutter_test.dart';
import 'package:simpletv/data/models/channel.dart';
import 'package:simpletv/data/services/player_service.dart';
import 'package:simpletv/ui/view_models/player_view_model.dart';
import 'package:window_manager/legacy.dart';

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
  test('toggleFullscreen flag stays in sync with the window state', () async {
    final vm = PlayerViewModel(playerService: _FakePlayerService());
    addTearDown(vm.dispose);
    // The flag must reflect the window's actual state, whether the
    // request succeeded or the window rejected it.
    await vm.toggleFullscreen();
    final actual = await windowManager.isFullScreen();
    expect(vm.isFullscreen, actual);
  });
}
