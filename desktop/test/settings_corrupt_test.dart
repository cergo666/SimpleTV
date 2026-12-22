import 'dart:convert';

import 'package:flutter_test/flutter_test.dart';
import 'package:shared_preferences/shared_preferences.dart';
import 'package:simpletv/data/repositories/settings_repository.dart';
import 'package:simpletv/data/models/settings_model.dart';

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();

  test('init preserves a corrupt stored sources value', () async {
    SharedPreferences.setMockInitialValues({'sources': 'not-json'});
    final settings = SettingsRepository();
    await settings.init();
    // Reads fall back to defaults, but the raw value must not be
    // clobbered, so a later fix can still recover custom sources.
    expect(settings.sources, Defaults.sources);
    final prefs = await SharedPreferences.getInstance();
    expect(prefs.getString('sources'), 'not-json');
  });

  test('init writes defaults on first run', () async {
    SharedPreferences.setMockInitialValues({});
    final settings = SettingsRepository();
    await settings.init();
    final prefs = await SharedPreferences.getInstance();
    expect(
      prefs.getString('sources'),
      jsonEncode(Defaults.sources.map((e) => e.toJson()).toList()),
    );
  });
}
