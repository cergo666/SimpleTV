import 'dart:convert';
import 'dart:io';

import 'package:crypto/crypto.dart';
import 'package:http/http.dart' as http;
import 'package:package_info_plus/package_info_plus.dart';

class AppUpdate {
  final String version;
  final Map<String, String> assets;
  final Map<String, String> checksums;
  final String? checksumsUrl;
  final String releaseUrl;

  const AppUpdate({
    required this.version,
    required this.assets,
    this.checksums = const {},
    required this.checksumsUrl,
    required this.releaseUrl,
  });
}

/// Проверка и установка обновлений с GitHub Releases без обращений к REST API.
class UpdateService {
  static const _releaseBase = 'https://github.com/cergo666/SimpleTV/releases';
  static const _checksumsUrl = '$_releaseBase/latest/download/SHA256SUMS';
  static final _checksumLine = RegExp(r'^([0-9a-fA-F]{64})\s+\*?(\S+)$');
  static final _assetVersion = RegExp(r'^SimpleTV-(\d+\.\d+\.\d+)(?:\.apk|-)');
  final http.Client _client = http.Client();

  Future<AppUpdate?> check() async {
    final current = (await PackageInfo.fromPlatform()).version;
    final response = await _client
        .get(
          Uri.parse(_checksumsUrl),
          headers: {'Accept': 'text/plain', 'User-Agent': 'SimpleTV/$current'},
        )
        .timeout(const Duration(seconds: 12));
    if (response.statusCode != 200) return null;
    return parseChecksums(response.body, current);
  }

  static AppUpdate? parseChecksums(String body, String currentVersion) {
    String? version;
    final assets = <String, String>{};
    final checksums = <String, String>{};
    for (final rawLine in const LineSplitter().convert(body)) {
      final match = _checksumLine.firstMatch(rawLine.trim());
      if (match == null) continue;
      final hash = match.group(1)!.toLowerCase();
      final name = match.group(2)!;
      final versionMatch = _assetVersion.firstMatch(name);
      if (versionMatch == null) continue;
      final candidateVersion = versionMatch.group(1)!;
      version ??= candidateVersion;
      if (candidateVersion != version) continue;
      assets[name] = '$_releaseBase/download/v$version/$name';
      checksums[name] = hash;
    }
    if (version == null ||
        assets.isEmpty ||
        !isNewer(version, currentVersion)) {
      return null;
    }
    return AppUpdate(
      version: version,
      assets: assets,
      checksums: checksums,
      checksumsUrl: '$_releaseBase/download/v$version/SHA256SUMS',
      releaseUrl: '$_releaseBase/tag/v$version',
    );
  }

  Future<File> download(
    AppUpdate update,
    String assetName,
    void Function(double progress) onProgress,
  ) async => (await _downloadVerified(update, assetName, onProgress)).file;

  Future<({File file, String checksum})> _downloadVerified(
    AppUpdate update,
    String assetName,
    void Function(double progress) onProgress,
  ) async {
    final url = update.assets[assetName];
    if (url == null) throw StateError('Release asset not found: $assetName');
    final expected =
        update.checksums[assetName] ?? await _checksum(update, assetName);
    if (expected == null) {
      throw const FormatException('Missing SHA256SUMS');
    }
    // Приватный одноразовый каталог: предсказуемый путь в общем /tmp позволял
    // другому локальному пользователю подменить файл между проверкой
    // контрольной суммы и установкой (CWE-377). Файлы не переиспользуем.
    final directory = await Directory.systemTemp.createTemp('simpletv-update-');
    final target = File('${directory.path}${Platform.pathSeparator}$assetName');
    final temporary = File('${target.path}.part');
    try {
      final request = http.Request('GET', Uri.parse(url));
      request.headers['User-Agent'] = 'SimpleTV/${update.version}';
      final response = await _client
          .send(request)
          .timeout(const Duration(seconds: 20));
      if (response.statusCode != 200) {
        throw HttpException('HTTP ${response.statusCode}', uri: Uri.parse(url));
      }
      final total = response.contentLength ?? -1;
      var written = 0;
      final sink = temporary.openWrite();
      try {
        await for (final chunk in response.stream.timeout(
          const Duration(seconds: 30),
        )) {
          sink.add(chunk);
          written += chunk.length;
          if (total > 0) {
            onProgress((written / total).clamp(0, 1).toDouble());
          }
        }
      } finally {
        await sink.close();
      }
      if (await _sha256(temporary) != expected) {
        throw const FormatException('Update checksum mismatch');
      }
      await temporary.rename(target.path);
      onProgress(1);
      return (file: target, checksum: expected);
    } catch (_) {
      try {
        await directory.delete(recursive: true);
      } catch (_) {}
      rethrow;
    }
  }

  /// Запускает установщик и завершает текущий процесс.
  Future<bool> install(
    AppUpdate update, {
    void Function(double progress)? onProgress,
  }) async {
    final progress = onProgress ?? (_) {};
    if (Platform.isWindows) {
      final portable = Platform.resolvedExecutable.toLowerCase().contains(
        '${Platform.pathSeparator}portable${Platform.pathSeparator}',
      );
      final assetName =
          'SimpleTV-${update.version}-${portable ? 'Portable.exe' : 'Setup.exe'}';
      final file = await download(update, assetName, progress);
      try {
        if (portable) {
          await Process.start(
            file.path,
            const [],
            mode: ProcessStartMode.detached,
          );
        } else {
          await Process.start(file.path, const [
            '/SILENT',
            '/SUPPRESSMSGBOXES',
            '/NORESTART',
            '/CLOSEAPPLICATIONS',
          ], mode: ProcessStartMode.detached);
        }
      } catch (_) {
        // Do not exit when the installer failed to start: the caller
        // reports the failure and the current version keeps running.
        return false;
      }
      exit(0);
    }

    if (Platform.isLinux) {
      final current = Platform.environment['APPIMAGE'];
      if (current == null || current.isEmpty) return false;
      final assetName = 'SimpleTV-${update.version}-x86_64.AppImage';
      final downloaded = await _downloadVerified(update, assetName, progress);
      final staged = '$current.new';
      try {
        await Process.run('chmod', ['+x', downloaded.file.path]);
        await downloaded.file.copy(staged);
        // Копия проверяется ещё раз: установка запускает её от имени пользователя.
        if (await _sha256(File(staged)) != downloaded.checksum) {
          await File(staged).delete();
          throw const FormatException('Update checksum mismatch');
        }
      } finally {
        try {
          await downloaded.file.parent.delete(recursive: true);
        } catch (_) {}
      }
      try {
        await Process.start(
          'sh',
          [
            '-c',
            'while kill -0 "\$PID" 2>/dev/null; do sleep 0.2; done; '
                'mv -f "\$NEW" "\$CURRENT"; chmod +x "\$CURRENT"; '
                'nohup "\$CURRENT" >/dev/null 2>&1 &',
          ],
          environment: {'PID': '$pid', 'NEW': staged, 'CURRENT': current},
          mode: ProcessStartMode.detached,
        );
      } catch (_) {
        return false;
      }
      exit(0);
    }
    return false;
  }

  Future<String?> _checksum(AppUpdate update, String assetName) async {
    final url = update.checksumsUrl;
    if (url == null) return null;
    final response = await _client
        .get(
          Uri.parse(url),
          headers: {'User-Agent': 'SimpleTV/${update.version}'},
        )
        .timeout(const Duration(seconds: 12));
    if (response.statusCode != 200) return null;
    for (final line in const LineSplitter().convert(response.body)) {
      final parts = line.trim().split(RegExp(r'\s+'));
      if (parts.length >= 2 && parts.last == assetName) {
        return parts.first.toLowerCase();
      }
    }
    return null;
  }

  Future<String> _sha256(File file) async {
    final digest = await sha256.bind(file.openRead()).first;
    return digest.toString();
  }

  static bool isNewer(String remote, String current) {
    List<int> parts(String value) => value
        .replaceFirst(RegExp(r'^v'), '')
        .split('-')
        .first
        .split('.')
        .map((part) => int.tryParse(part) ?? 0)
        .toList();
    final remoteParts = parts(remote);
    final currentParts = parts(current);
    for (var i = 0; i < remoteParts.length || i < currentParts.length; i++) {
      final r = i < remoteParts.length ? remoteParts[i] : 0;
      final c = i < currentParts.length ? currentParts[i] : 0;
      if (r != c) return r > c;
    }
    return false;
  }

  void dispose() => _client.close();
}
