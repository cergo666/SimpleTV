import 'dart:io';

/// Единый канал диагностики для сервисов и репозиториев вне виджет-дерева.
///
/// Раньше молчаливые `catch (_) {}` в загрузке плейлистов и резолвере
/// не оставляли никаких следов: чинить «канал не открылся» приходилось
/// вслепую. Сообщения пишутся в stderr только при `SIMPLETV_LOG=1`,
/// чтобы обычная эксплуатация не засорялась выводом.
class AppLog {
  AppLog._();

  static final bool enabled = Platform.environment['SIMPLETV_LOG'] == '1';

  static void write(String message) {
    if (enabled) stderr.writeln('[SimpleTV] $message');
  }
}
