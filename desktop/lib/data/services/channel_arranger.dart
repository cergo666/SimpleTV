import '../models/channel.dart';
import 'text_helper.dart';

class ArrangerOptions {
  final bool hideSdDuplicates;
  final bool hideTimezones;
  final bool standardOrder;
  final bool mergeOtt;
  final bool hideAdult;
  final bool preferMaxQuality;

  const ArrangerOptions({
    this.hideSdDuplicates = true,
    this.hideTimezones = true,
    this.standardOrder = true,
    this.mergeOtt = true,
    this.hideAdult = true,
    this.preferMaxQuality = true,
  });
}

class ChannelArranger {
  static final List<List<String>> _standard = [
    ['первый канал', 'первый', '1 канал'],
    ['россия 1', 'россия'],
    ['матч тв', 'матч', 'матч!'],
    ['нтв'],
    ['пятый канал', '5 канал', 'петербург 5 канал'],
    ['россия к', 'россия культура', 'культура'],
    ['россия 24'],
    ['карусель'],
    ['отр'],
    ['тв центр', 'твц', 'тв центр москва'],
    ['рен тв', 'рен'],
    ['спас'],
    ['стс'],
    ['домашний'],
    ['тв 3', 'тв3'],
    ['пятница', 'пятница!'],
    ['звезда'],
    ['мир'],
    ['тнт'],
    ['муз тв'],
  ].map((list) => list.map((a) => _looseKey(a)).toList()).toList();

  static final _tzRegex = RegExp(
    r'(\s|\()[+−\-]\s?\d{1,2}(\s?ч\.?)?\)?(\s|$)|'
    r'\(\s*(восток|орбита|дальний восток|сибирь|урал)\s*\)|'
    r'\bорбита\b|\butc\s?[+−\-]\s?\d',
    caseSensitive: false,
  );

  static final _ottRegex = RegExp(
    r'(?<![а-яёa-z0-9])(?:ott|отт)(?![а-яёa-z0-9])',
    caseSensitive: false,
  );
  static final _ottMarkerRegex = RegExp(
    r'\s*[(\[]?\s*(?<![а-яёa-z0-9])(?:ott|отт)(?![а-яёa-z0-9])\s*[)\]]?',
    caseSensitive: false,
  );

  static final _adultRegex = RegExp(
    r'\b(18\+|xxx|brazzers|hustler|babes|playboy|exxxotica|dorcel|penthouse|candy|erox|erotika|erotic|эротика|эрокс|шалун|flirt)\b|'
    r'русская\s*ночь|ночной\s*клуб|red\s*lips|blue\s*hustler|barely\s*legal',
    caseSensitive: false,
  );

  static final _adultGroupRegex = RegExp(
    r'взросл|18\+|xxx|эротик|adult|ночн|night|секс|porn|порно',
    caseSensitive: false,
  );

  static bool isAdult(String name, String? group) {
    if (group != null && _adultGroupRegex.hasMatch(group)) return true;
    return _adultRegex.hasMatch(name);
  }

  static bool isOtherTimezone(String name) => _tzRegex.hasMatch(name);

  static final _uhd = RegExp(r'(?:^| )(?:[48] ?[kк]|uhd|2160(?: ?p)?)(?: |$)');
  static final _hd = RegExp(
    r'(?:^| )(?:hd|fhd|1080(?: ?p)?|720(?: ?p)?)(?: |$)',
  );

  static bool isUhd(String name) => _uhd.hasMatch(_channelKey(name));

  static bool isHd(String name) {
    final key = _channelKey(name);
    return _uhd.hasMatch(key) || _hd.hasMatch(key);
  }

  static bool isOtt(String name) => _ottRegex.hasMatch(name);

  static String cleanOtt(String name) => name
      .replaceAll(_ottMarkerRegex, ' ')
      .replaceAll(RegExp(r'\s+'), ' ')
      .trim();

  static String _channelKey(String name) => TextHelper.channelKey(name);

  static String _looseKey(String name) => TextHelper.looseKey(name);

  static int _variantScore(StreamVariant v) {
    final u = v.url.toLowerCase();
    final s = v.sourceName.toLowerCase();
    var score = 100;
    if (u.contains('4k') ||
        u.contains('uhd') ||
        u.contains('2160') ||
        s.contains('4k') ||
        s.contains('uhd')) {
      score = 400;
    } else if (u.contains('1080') ||
        u.contains('fhd') ||
        s.contains('1080') ||
        s.contains('fhd')) {
      score = 300;
    } else if (u.contains('720') || u.contains('hd') || s.contains('hd')) {
      score = 200;
    }
    return score;
  }

  static int _sourcePriority(StreamVariant variant) {
    // Приоритет по kind, а не по имени: переименование источника не должно
    // менять порядок вариантов и ломать Beeline-архив.
    if (variant.kind == StreamKind.beeline) return 0;
    final source = variant.sourceName.toLowerCase();
    final isWink =
        variant.kind == StreamKind.wink ||
        source == 'wink tv' ||
        source == 'wink tv (ott)';
    if (isWink) {
      return variant.isOtt || source.endsWith(' (ott)') ? 1 : 2;
    }
    return 3;
  }

  static final _sdPath = RegExp(
    r'/(?:ch_[^/]*sd|sd)(?:[_.-]|/|$)',
    caseSensitive: false,
  );

  static bool _isExplicitSd(StreamVariant variant) =>
      _sdPath.hasMatch(Uri.tryParse(variant.url)?.path ?? '');

  static List<Channel> arrange(List<Channel> list, ArrangerOptions options) {
    var out = list;
    if (options.hideAdult) {
      out = out.where((c) => !isAdult(c.name, c.group)).toList();
    }
    if (options.hideTimezones) {
      out = out.where((c) => !isOtherTimezone(c.name)).toList();
    }
    out = _consolidate(out, options);
    if (options.standardOrder) {
      out = _order(out, options.preferMaxQuality);
    }

    out = out.map((channel) {
      var variants = channel.variants;
      if (options.hideSdDuplicates && isHd(channel.name)) {
        final nonSd = variants
            .where((variant) => !_isExplicitSd(variant))
            .toList();
        if (nonSd.isNotEmpty) variants = nonSd;
      }
      final ordered = variants.indexed.toList()
        ..sort((a, b) {
          final priority = _sourcePriority(a.$2)
              .compareTo(_sourcePriority(b.$2));
          if (priority != 0) return priority;
          final quality = options.preferMaxQuality
              ? _variantScore(b.$2).compareTo(_variantScore(a.$2))
              : 0;
          return quality != 0 ? quality : a.$1.compareTo(b.$1);
        });
      return channel.copyWith(
        variants: ordered.map((entry) => entry.$2).toList(),
      );
    }).toList();

    return out.asMap().entries.map((e) {
      return e.value.copyWith(number: e.key + 1);
    }).toList();
  }

  static final _slots = {
    for (final (index, aliases) in _standard.indexed)
      for (final name in aliases) name: index,
  };
  static const _aliases = {
    'иллюзион +': 'иллюзион+',
    'феникс плюс кино': 'феникс+ кино',
    'настоящее страшное тв': 'настоящее страшное телевидение',
    'кухня тв': 'кухня',
    'fashion tv': 'fashiontv',
    'food time': 'foodtime',
    'udar': 'удар',
    'amedia 1': 'a 1',
    'amedia 2': 'a 2',
    'kinoliving': 'киноливинг',
    'видеокассета': 'vhs ka',
    'телеканал 360': '360',
    '365 дней': '365 дней тв',
    'magnat': 'магнат',
    'наука 2 0': 'наука',
    'техно 24': 'т 24',
    'top secret': 'совершенно секретно',
    'bridge tv': 'bridge',
    'bridge tv classic': 'bridge classic',
    'bridge tv hits': 'bridge hits',
    'bridge tv русский хит': 'bridge русский хит',
    'vostok tv': 'восток тв',
    'жара tv': 'жара',
    'ru tv': 'ру тв',
    'musicbox russia': 'music box russian',
    'women s magazine': 'женский журнал',
    'zooпарк': 'зоопарк',
    'rtg': 'rtg tv',
  };
  static final _quality = RegExp(
    r'(?:^| )(?:hd|fhd|uhd|sd|[48] ?[kк]|(?:720|1080|2160)(?: ?p)?)(?= |$)',
  );

  static String _family(String name) {
    final key = _channelKey(cleanOtt(name))
        .replaceAll(_quality, ' ')
        .replaceAll(RegExp(r'\s+'), ' ')
        .trim();
    final index = _slots[key];
    return index == null ? _aliases[key] ?? key : _standard[index].first;
  }

  static List<Channel> _consolidate(
    List<Channel> list,
    ArrangerOptions options,
  ) {
    final groups = <(String, int, bool), List<Channel>>{};
    for (final ch in list) {
      final family = _family(ch.name);
      final tier = isUhd(ch.name)
          ? 2
          : !options.hideSdDuplicates && isHd(ch.name)
          ? 1
          : 0;
      final key = (
        family.isEmpty ? ch.key : family,
        tier,
        !options.mergeOtt && isOtt(ch.name),
      );
      groups.putIfAbsent(key, () => []).add(ch);
    }
    return groups.values.map((group) {
      if (group.length == 1) return group.first;
      // Keep quality provenance until selection: an SD URL need not contain "SD".
      final hd = group
          .where(
            (ch) => isHd(ch.name) && ch.variants.any((v) => !_isExplicitSd(v)),
          )
          .toList();
      final selected = options.hideSdDuplicates && hd.isNotEmpty ? hd : group;
      final base = selected.firstWhere(
        (ch) => !isOtt(ch.name),
        orElse: () => selected.first,
      );
      final seen = <String>{};
      final variants = <StreamVariant>[];
      for (final ch in selected) {
        final ott = isOtt(ch.name) && !isOtt(base.name);
        for (final v in ch.variants) {
          if (!seen.add(v.url)) continue;
          variants.add(
            !ott || isOtt(v.sourceName)
                ? v
                : StreamVariant(
                    url: v.url,
                    sourceName: '${v.sourceName} (OTT)',
                    kind: v.kind,
                    userAgent: v.userAgent,
                    referer: v.referer,
                    clearKey: v.clearKey,
                    catchup: v.catchup,
                    catchupDays: v.catchupDays,
                    isOtt: true,
                  ),
          );
        }
      }
      return base.copyWith(variants: variants);
    }).toList();
  }

  static final _sports = RegExp(r'^(?:спорт|sports?\b)');
  static final _movies = RegExp(
    r'^(?:кино|фильм|сериал|movies?\b|films?\b|cinema\b)',
  );

  static List<Channel> _order(List<Channel> list, bool preferMaxQuality) {
    final buttons = List<Channel?>.filled(_standard.length, null);
    final sports = <Channel>[];
    final movies = <Channel>[];
    final rest = <String, List<Channel>>{};
    for (final ch in list) {
      final index = _slots[_family(ch.name)];
      if (index == null) continue;
      final current = buttons[index];
      if (current == null ||
          (isHd(current.name) != preferMaxQuality &&
              isHd(ch.name) == preferMaxQuality)) {
        buttons[index] = ch;
      }
    }
    final first = buttons.nonNulls.toList();
    final used = first.map((ch) => ch.key).toSet();
    for (final ch in list) {
      if (used.contains(ch.key)) continue;
      final group = ch.group.trim().toLowerCase();
      if (_sports.hasMatch(group)) {
        sports.add(ch);
      } else if (_movies.hasMatch(group)) {
        movies.add(ch);
      } else {
        rest.putIfAbsent(group, () => []).add(ch);
      }
    }
    return [...first, ...sports, ...movies, ...rest.values.expand((g) => g)];
  }
}
