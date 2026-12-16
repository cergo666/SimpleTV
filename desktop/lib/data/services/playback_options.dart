/// Опции libavformat/mpv, без которых живые HLS и DASH на десктопе не стартуют.
class PlaybackOptions {
  /// Локальный файл, выбранный самим пользователем, может ссылаться на свои
  /// сегменты/ключи по file: и использовать нестандартные расширения.
  static const localProtocols =
      'udp,rtp,tcp,tls,data,file,http,https,crypto,httpproxy';

  /// Сетевой поток не должен уметь открывать локальные файлы: иначе
  /// враждебный m3u8 вытаскивает file:///… через сегменты или ключи (CWE-73).
  /// Поэтому file: в whitelist нет, а проверка расширений HLS не отключена.
  static const remoteProtocols =
      'udp,rtp,tcp,tls,data,http,https,crypto,httpproxy';

  /// Эквивалент `--http-reconnect` из vlcrc рабочего simpleTV.
  /// reconnect_streamed ломает live-HLS на новых FFmpeg: EOF сегмента
  /// воспринимается как обрыв стрима и уходит в бесконечный reconnect-цикл.
  static const streamOptions =
      'reconnect=1,reconnect_on_network_error=1,'
      'reconnect_delay_max=5,timeout=20000000';

  static final _windowsPath = RegExp(r'^[a-zA-Z]:[\\/]');
  static final _hexKey = RegExp(r'^[0-9a-fA-F]{32}$');

  static bool isLocalSource(String? url) {
    if (url == null || url.isEmpty) return false;
    if (_windowsPath.hasMatch(url) ||
        url.startsWith(r'\\') ||
        url.startsWith('/')) {
      return true;
    }
    final uri = Uri.tryParse(url);
    // Битый URL трактуем как сетевой (fail-closed): file: не открываем.
    if (uri == null) return false;
    return uri.scheme.isEmpty || uri.scheme.toLowerCase() == 'file';
  }

  static String lavfOptions(String? clearKey, {String? url}) {
    final local = isLocalSource(url);
    final protocols = local ? localProtocols : remoteProtocols;
    final extensions = local ? ',allowed_extensions=ALL' : '';
    final base =
        'seg_max_retry=5,strict=experimental$extensions,'
        'protocol_whitelist=[$protocols]';
    final key = clearKey?.trim() ?? '';
    if (!_hexKey.hasMatch(key)) return base;
    // decryption_key — старые сборки FFmpeg, cenc_decryption_key — DASH CENC в FFmpeg 6+.
    return '$base,decryption_key=$key,cenc_decryption_key=$key';
  }

  /// Подсказка демуксера по адресу. Пустая строка — автоопределение.
  static String lavfFormat(String url) {
    final clean = url.split(r'$OPT').first.split('|').first;
    final path = Uri.tryParse(clean)?.path.toLowerCase() ?? clean.toLowerCase();
    if (path.endsWith('.m3u8')) return 'hls';
    if (path.endsWith('.mpd')) return 'dash';
    if (path.endsWith('.ts')) return 'mpegts';
    return '';
  }
}
