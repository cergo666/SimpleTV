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
  Future<void> setVolume(double vol) async {}

  @override
  void dispose() => _states.close();
}

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();

  test('quick digits accumulate up to five digits', () {
    final vm = PlayerViewModel(playerService: _FakePlayerService());
    addTearDown(vm.dispose);
    for (final digit in ['1', '2', '3', '4', '5', '6']) {
      vm.onDigit(digit);
    }
    expect(vm.quickDigits, '12345');
  });

  test('setVolume clamps to the 0-100 range', () {
    final vm = PlayerViewModel(playerService: _FakePlayerService());
    addTearDown(vm.dispose);
    vm.setVolume(150);
    expect(vm.volumeOverlay, 100.0);
    vm.setVolume(-10);
    expect(vm.volumeOverlay, 0.0);
    expect(vm.isMuted, isTrue);
  });
}
