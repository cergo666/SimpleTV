import 'package:flutter_test/flutter_test.dart';
import 'package:simpletv/data/services/update_service.dart';

void main() {
  test('compares numeric version segments', () {
    expect(UpdateService.isNewer('1.3.0', '1.2.0'), isTrue);
    expect(UpdateService.isNewer('v1.2.1', '1.2.0'), isTrue);
    expect(UpdateService.isNewer('1.2.0', '1.1.9'), isTrue);
    expect(UpdateService.isNewer('1.2.0', '1.2.0'), isFalse);
    expect(UpdateService.isNewer('1.1.9', '1.2.0'), isFalse);
  });

  test('ignores prerelease suffix for comparison', () {
    expect(UpdateService.isNewer('1.3.0-beta', '1.2.0'), isTrue);
    expect(UpdateService.isNewer('1.2.0-beta', '1.2.0'), isFalse);
  });

  test('parses SHA256SUMS into direct release asset URLs and checksums', () {
    final hashWin = 'a' * 64;
    final hashLinux = 'b' * 64;
    final body =
        '''
$hashWin  SimpleTV-1.5.0-Setup.exe
$hashLinux *SimpleTV-1.5.0-x86_64.AppImage
invalid line
''';

    final update = UpdateService.parseChecksums(body, '1.4.3');
    expect(update, isNotNull);
    expect(update!.version, '1.5.0');
    expect(
      update.assets['SimpleTV-1.5.0-Setup.exe'],
      'https://github.com/cergo666/SimpleTV/releases/download/v1.5.0/SimpleTV-1.5.0-Setup.exe',
    );
    expect(update.checksums['SimpleTV-1.5.0-Setup.exe'], hashWin);
    expect(update.checksums['SimpleTV-1.5.0-x86_64.AppImage'], hashLinux);
    expect(
      update.releaseUrl,
      'https://github.com/cergo666/SimpleTV/releases/tag/v1.5.0',
    );

    expect(
      UpdateService.parseChecksums(
        '$hashWin  SimpleTV-1.4.3-Setup.exe',
        '1.4.3',
      ),
      isNull,
    );
  });
}
