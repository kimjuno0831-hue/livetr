// 재생 진단: 영상 하나를 열 때마다 무슨 일이 있었는지 기록하고,
// 문제가 생기면 원인을 짐작해서 플레이어 위에 바로 보여줌.
// 플레이어 위 '재생 문제' 표시나 번역 빠른 설정(文A) → '재생 진단'에서 자세히 볼 수 있음.
import 'dart:async';

import 'package:PiliPlus/http/browser_ua.dart';
import 'package:PiliPlus/http/constants.dart';
import 'package:PiliPlus/ko/ko_dm.dart';
import 'package:PiliPlus/ko/ko_translate.dart';
import 'package:PiliPlus/models/common/video/cdn_type.dart';
import 'package:PiliPlus/models/video/play/url.dart';
import 'package:PiliPlus/pages/setting/widgets/select_dialog.dart';
import 'package:PiliPlus/utils/accounts.dart';
import 'package:PiliPlus/utils/device_utils.dart';
import 'package:PiliPlus/utils/storage.dart';
import 'package:PiliPlus/utils/storage_key.dart';
import 'package:PiliPlus/utils/storage_pref.dart';
import 'package:PiliPlus/utils/utils.dart';
import 'package:PiliPlus/utils/video_utils.dart';
import 'package:dio/dio.dart';
import 'package:flutter_smart_dialog/flutter_smart_dialog.dart';
import 'package:material_ui/material_ui.dart';

// 문제 종류 → 화면에 보여줄 쉬운 말과 해결 순서가 정해짐
enum KoTrouble {
  info('영상 정보를 못 받았어요', '빌리빌리에서 영상 주소를 받지 못했어요. 잠깐 끊긴 것이면 다시 불러오면 돼요.'),
  refused('영상 서버가 연결을 거부했어요', '인터넷 문제가 아니라, 지금 연결된 영상 서버가 안 받아주는 거예요. 다른 서버로 바꾸면 돼요.'),
  slow('영상 서버가 느려요', '지금 화질을 감당할 만큼 빨리 받아지지 않아서 자꾸 멈춰요.'),
  device('이 화질을 폰이 버거워해요', '영상은 잘 받아지는데 폰이 제때 재생하지 못해요. 재생 방식을 바꾸거나 화질을 낮추면 돼요.'),
  network('인터넷 연결이 불안해요', '영상 서버에 아예 연결되지 않아요. 와이파이나 데이터가 켜져 있는지 먼저 확인해 보세요.'),
  unknown('영상이 멈췄어요', '뚜렷한 원인은 못 찾았어요. 아래 순서대로 하나씩 해 보세요.'),
  switching('다른 서버로 바꾸는 중이에요', '자동으로 다시 연결하고 있어요. 조금만 기다려 주세요.');

  final String title;
  final String why;
  const KoTrouble(this.title, this.why);
}

enum _Fix { reload, server, quality, avc, cdn }

abstract final class KoDiag {
  // 영상 주소를 10MB씩 나눠서 요청 (mpv 옵션)
  static const netOptions = {'stream-lavf-o': 'request_size=10485760'};

  static const kShow = 'koDiagBadge';
  static bool get showBadge {
    try {
      return GStorage.setting.get(kShow, defaultValue: true) == true;
    } catch (_) {
      return true;
    }
  }

  static KoTrouble _kind = KoTrouble.unknown;
  // 이 영상에서 ✕ 를 눌렀는지
  static bool _dismissed = false;
  static final Set<_Fix> _triedFix = {};
  static String? Function()? _lowerQuality;
  static bool Function()? _useAvc;
  static int? _okSince;
  // 마지막으로 제대로 재생된 위치 (오류가 나면 플레이어 위치는 0으로 돌아가므로 따로 기억)
  static Duration? lastPos;
  // 문제가 아직 안 풀렸는지 (✕ 로 숨겨도 유지)
  static bool _active = false;

  static void dismiss() {
    _dismissed = true;
    problem.value = null;
  }

  static void _show(KoTrouble k) {
    _kind = k;
    _okSince = null;
    _active = true;
    if (!_dismissed) problem.value = k;
  }

  // 플레이어 위에 띄울 짧은 문제 설명 (없으면 null)
  static final ValueNotifier<KoTrouble?> problem = ValueNotifier(null);

  static final List<String> _log = [];
  static final List<String> _mpv = [];
  static final Stopwatch _sw = Stopwatch();

  static String _what = '';
  static VoidCallback? _reload;
  static VoidCallback? _refresh;
  static String Function(String)? _prop;

  static bool _apiOk = false;
  static String? _apiErr;
  static int? _apiMs;
  static int? _openAt;
  static int? _firstFrameMs;
  static int? _bufStart;
  static int _bufCount = 0;
  static int _bufTotalMs = 0;
  static bool _wantPlay = false;
  static String? _lastError;

  static String? _qa;
  static String? _codec;
  static int? _videoBw;
  static int? _audioBw;
  static String? _videoUrl;
  static String? _audioUrl;
  static BaseItem? _sample;

  static List<String> _videoAll = const [];
  static List<String> _audioAll = const [];
  static final Set<String> _tried = {};
  static Future<void> Function(bool isAudio, String url)? _switch;
  static bool _saw403 = false;
  static int _switches = 0;

  static String? _probeText;
  static int? _probeStatus;
  static double? _probeSpeed; // MB/s
  static bool _probing = false;

  static Timer? _watch;
  static String? _verdict;

  static int get _ms => _sw.elapsedMilliseconds;

  static String _t(int ms) => '+${(ms / 1000).toStringAsFixed(2)}s';

  static void ev(String msg) {
    try {
      if (!_sw.isRunning) _sw.start();
      _log.add('${_t(_ms)} $msg');
      if (_log.length > 80) _log.removeRange(0, _log.length - 80);
    } catch (_) {}
  }

  // 새 영상을 열기 시작할 때 (영상 정보 요청 직전)
  static void begin(
    String what, {
    VoidCallback? reload,
    Future<void> Function(bool isAudio, String url)? switchUrl,
    String? Function()? lowerQuality,
    bool Function()? useAvc,
  }) {
    try {
      _lowerQuality = lowerQuality;
      _useAvc = useAvc;
      // 다른 영상으로 넘어가면 ✕ 와 '해 봤음' 표시를 지움
      if (what != _what) {
        _dismissed = false;
        _triedFix.clear();
        lastPos = null;
      }
      _sw
        ..reset()
        ..start();
      _log.clear();
      _mpv.clear();
      _what = what;
      _reload = reload;
      _switch = switchUrl;
      _videoAll = const [];
      _audioAll = const [];
      _tried.clear();
      _saw403 = false;
      _switches = 0;
      _apiOk = false;
      _apiErr = null;
      _apiMs = null;
      _openAt = null;
      _firstFrameMs = null;
      _bufStart = null;
      _bufCount = 0;
      _bufTotalMs = 0;
      _wantPlay = false;
      _lastError = null;
      _qa = _codec = _videoUrl = _audioUrl = null;
      _videoBw = _audioBw = null;
      _sample = null;
      _probeText = null;
      _probeStatus = null;
      _probeSpeed = null;
      _verdict = null;
      _active = false;
      _watch?.cancel();
      problem.value = null;
      ev('영상 정보 요청 ($what)');
    } catch (_) {}
  }

  static void apiDone(bool ok, [String? err]) {
    _apiOk = ok;
    _apiMs = _ms;
    _apiErr = ok ? null : err;
    ev(ok ? '영상 정보 받음 (${_apiMs}ms)' : '영상 정보 실패: $err');
    if (!ok) {
      _setProblem('영상 정보를 못 받음: ${_short(err ?? '')}', KoTrouble.info);
    }
  }

  static void media({
    String? qa,
    String? codec,
    int? videoBw,
    int? audioBw,
    String? videoUrl,
    String? audioUrl,
    BaseItem? sample,
    Iterable<String>? videoAll,
    Iterable<String>? audioAll,
  }) {
    if (videoAll != null) _videoAll = videoAll.toList();
    if (audioAll != null) _audioAll = audioAll.toList();
    if (videoUrl != null) _tried.add(videoUrl);
    if (audioUrl != null && audioUrl.isNotEmpty) _tried.add(audioUrl);
    _qa = qa;
    _codec = codec;
    _videoBw = videoBw;
    _audioBw = audioBw;
    _videoUrl = videoUrl;
    _audioUrl = audioUrl;
    _sample = sample;
    ev('화질 $qa · 코덱 $codec · 서버 ${_host(videoUrl)}');
  }

  // 플레이어에 주소를 넘길 때
  static void onOpen({
    required String Function(String) prop,
    required VoidCallback refresh,
    bool isLive = false,
  }) {
    if (isLive) return;
    _prop = prop;
    _refresh = refresh;
    _openAt = _ms;
    _firstFrameMs = null;
    ev('플레이어 열기');
    // 10초 안에 첫 화면이 안 나오면 문제로 봄
    _watch?.cancel();
    _watch = Timer(const Duration(seconds: 10), () {
      if (_firstFrameMs == null && _wantPlay) {
        ev('10초 동안 첫 화면이 안 나옴');
        _diagnose('시작이 너무 느림');
      }
    });
  }

  static void onPlaying(bool playing) {
    if (playing != _wantPlay) ev(playing ? '재생' : '멈춤');
    _wantPlay = playing;
  }

  static void onPosition(Duration pos) {
    if (pos > Duration.zero) lastPos = pos;
    if (_firstFrameMs == null && _openAt != null && pos.inMilliseconds > 0) {
      _firstFrameMs = _ms - _openAt!;
      ev('첫 화면 (열고 나서 ${_firstFrameMs}ms)');
    }
    // 4초 동안 문제없이 재생되면 표시를 스스로 지움
    if (_active && _bufStart == null && pos.inMilliseconds > 0) {
      final since = _okSince ??= _ms;
      if (_ms - since >= 4000) {
        ev('다시 정상 재생');
        _active = false;
        problem.value = null;
        _okSince = null;
      }
    }
  }

  static Timer? _bufTimer;

  static void onBuffering(bool buffering) {
    if (_openAt == null) return;
    if (buffering) {
      if (_bufStart != null) return;
      _bufStart = _ms;
      _okSince = null;
      _bufCount++;
      _bufTimer?.cancel();
      // 5초 넘게 멈춰 있으면 원인 찾기
      _bufTimer = Timer(const Duration(seconds: 5), () {
        if (_bufStart != null && _wantPlay) {
          ev('5초 넘게 로딩 중');
          _diagnose('로딩이 길어짐');
        }
      });
    } else {
      _bufTimer?.cancel();
      if (_bufStart == null) return;
      final d = _ms - _bufStart!;
      _bufStart = null;
      _bufTotalMs += d;
      // 짧은 버퍼링(첫 로딩 포함)은 기록만
      if (d >= 800) ev('로딩 끝 (${(d / 1000).toStringAsFixed(1)}초)');
    }
  }

  static void onError(String event) {
    final e = event.split('\n').first;
    _lastError = e;
    ev('오류: ${_short(e, 160)}');
    if (e.contains('403') || e.contains('Forbidden')) {
      _setProblem('영상 서버가 접근을 거부함 (403)', KoTrouble.refused);
    } else if (e.startsWith('Could not open codec')) {
      // 소프트웨어 방식으로 넘어가서 잘 나오는 일이 많으므로, 3초 뒤에도 안 나오면 알림
      _verdict = '이 기기에서 코덱을 못 엶: ${_short(e)}';
      Timer(const Duration(seconds: 3), () {
        if (_firstFrameMs == null && _wantPlay) _show(KoTrouble.device);
      });
    } else if (e.startsWith('Failed to open') ||
        e.startsWith('Can not open') ||
        e.startsWith('tcp:')) {
      _diagnose('영상 주소 열기 실패');
    }
  }

  static void mpvLog(String level, String prefix, String text) {
    try {
      if (text.contains('HTTP error 403')) _saw403 = true;
      final line = '${_t(_ms)} [$level] $prefix: ${_short(text.trim(), 200)}';
      if (_mpv.isNotEmpty && _mpv.last.endsWith(line.substring(line.indexOf(' ')))) {
        return;
      }
      _mpv.add(line);
      if (_mpv.length > 30) _mpv.removeAt(0);
    } catch (_) {}
  }

  // 영상/오디오 주소를 못 열면(403 등) 같은 영상의 다른 서버 주소로 바로 바꿔서 다시 열기.
  // 처리했으면 true (원래의 3초 뒤 같은 주소 다시 열기는 건너뜀).
  static bool tryFallback(String event) {
    try {
      const head = 'Failed to open ';
      if (!event.startsWith(head)) return false;
      var failed = event.substring(head.length).split('\n').first.trim();
      // mpv는 주소 끝에 마침표를 붙임
      if (failed.endsWith('.') &&
          (failed.substring(0, failed.length - 1) == _videoUrl ||
              failed.substring(0, failed.length - 1) == _audioUrl ||
              _tried.contains(failed.substring(0, failed.length - 1)))) {
        failed = failed.substring(0, failed.length - 1);
      }
      final bool isAudio;
      if (failed == _videoUrl) {
        isAudio = false;
      } else if (failed == _audioUrl) {
        isAudio = true;
      } else {
        // 이미 바꾼 예전 주소에서 늦게 온 오류는 무시
        return _tried.contains(failed);
      }
      final all = isAudio ? _audioAll : _videoAll;
      String? next;
      for (final u in all) {
        if (!_tried.contains(u)) {
          next = u;
          break;
        }
      }
      final sw = _switch;
      if (next == null || sw == null || _switches >= 6) {
        ev('${isAudio ? '오디오' : '영상'} 주소를 열 수 없는데 바꿀 다른 서버가 없음');
        _setProblem(
          _saw403
              ? '영상 서버가 플레이어 요청을 거부함 (403), 다른 서버도 없음 — CDN 비교·바꾸기를 눌러보세요'
              : '영상 주소를 열 수 없음 — CDN 비교·바꾸기를 눌러보세요',
          KoTrouble.refused,
        );
        return false;
      }
      _tried.add(next);
      _switches++;
      if (isAudio) {
        _audioUrl = next;
      } else {
        _videoUrl = next;
      }
      ev(
        '${isAudio ? '오디오' : '영상'} 서버 ${_host(failed)}${_saw403 ? '(403)' : ''} → '
        '${_host(next)}(으)로 바꿔서 다시 열기',
      );
      _show(KoTrouble.switching);
      _openAt = null;
      _firstFrameMs = null;
      sw(isAudio, next);
      return true;
    } catch (e) {
      ev('서버 바꾸기 실패: $e');
      return false;
    }
  }

  static void _setProblem(String p, KoTrouble k) {
    _verdict = p;
    ev('판정: $p');
    _show(k);
  }

  // 문제가 생겼을 때: 지금 영상 주소를 직접 조금 받아보고 원인을 짐작
  static Future<void> _diagnose(String what) async {
    final url = _videoUrl;
    await probe();
    // 재는 동안 다른 영상으로 넘어갔거나 이미 다시 잘 나오면 띄우지 않음
    if (url != _videoUrl) return;
    if (_firstFrameMs != null && _bufStart == null) {
      ev('$what → 저절로 풀림');
      return;
    }
    final (k, text) = _judge(what);
    _setProblem(text, k);
  }

  static double get _needMBs =>
      ((_videoBw ?? 0) + (_audioBw ?? 0)) / 8 / 1000000;

  static (KoTrouble, String) _judge(String what) {
    if (!_apiOk && _apiErr != null) {
      return (KoTrouble.info, '영상 정보를 못 받음: ${_short(_apiErr!)}',);
    }
    if (_saw403 && _firstFrameMs == null) {
      return (KoTrouble.refused, '$what: 플레이어 요청만 서버가 거부함 (403, 앱에서 직접 받으면 정상) — CDN 비교·바꾸기',);
    }
    final st = _probeStatus;
    if (st != null && st >= 400) {
      return (KoTrouble.refused, '영상 서버가 거부함 ($st) — CDN을 바꿔보세요',);
    }
    if (_probeSpeed == null) {
      return (KoTrouble.network, '$what: 영상 서버에 연결이 안 됨 — 인터넷 연결이나 CDN 확인',);
    }
    final need = _needMBs;
    final sp = _probeSpeed!;
    final cache = _cacheSpeed();
    if (need > 0 && sp < need * 1.5) {
      return (KoTrouble.slow, '$what: 영상 서버 속도가 느림 (${sp.toStringAsFixed(2)}MB/s, '
          '이 화질엔 ${need.toStringAsFixed(2)}MB/s 필요) — CDN 바꾸기나 화질 낮추기',);
    }
    final drops = _drops();
    if (drops != null && drops > 30) {
      return (KoTrouble.device, '$what: 다운로드는 충분한데 기기가 영상을 늦게 풂 (프레임 $drops개 버림) — 코덱을 AVC로',);
    }
    if (cache != null && need > 0 && cache < need && sp >= need * 1.5) {
      return (KoTrouble.slow, '$what: 처음 연결은 빠른데 재생 중 받는 속도가 떨어짐 '
          '(${cache.toStringAsFixed(2)}MB/s) — CDN 바꾸기',);
    }
    return (KoTrouble.unknown, '$what: 서버 속도는 충분 (${sp.toStringAsFixed(1)}MB/s) — 자세히 눌러서 기록 확인',);
  }

  static double? _cacheSpeed() {
    try {
      final v = double.tryParse(_prop?.call('cache-speed') ?? '');
      return v == null ? null : v / 1000000;
    } catch (_) {
      return null;
    }
  }

  static int? _drops() {
    try {
      final a = int.tryParse(_prop?.call('frame-drop-count') ?? '') ?? 0;
      final b = int.tryParse(_prop?.call('decoder-frame-drop-count') ?? '') ?? 0;
      return a + b;
    } catch (_) {
      return null;
    }
  }

  static Dio? _dio;

  // 지금 영상 주소에서 앞부분 최대 2MB를 8초 동안 받아서 속도 측정
  static Future<void> probe() async {
    final url = _videoUrl;
    if (url == null || url.isEmpty || !url.startsWith('http') || _probing) return;
    _probing = true;
    _probeStatus = null;
    _probeSpeed = null;
    final dio = _dio ??= Dio(
      BaseOptions(
        connectTimeout: const Duration(seconds: 6),
        receiveTimeout: const Duration(seconds: 8),
        headers: {'user-agent': BrowserUa.pc, 'referer': HttpString.baseUrl},
        responseType: ResponseType.stream,
        validateStatus: (_) => true,
      ),
    );
    final sw = Stopwatch()..start();
    int got = 0;
    try {
      final res = await dio.get<ResponseBody>(
        url,
        options: Options(headers: {'range': 'bytes=0-2097151'}),
      );
      _probeStatus = res.statusCode;
      final ttfb = sw.elapsedMilliseconds;
      if ((res.statusCode ?? 0) < 400) {
        final done = Completer<void>();
        late final StreamSubscription sub;
        final limit = Timer(const Duration(seconds: 8), () {
          sub.cancel();
          if (!done.isCompleted) done.complete();
        });
        sub = res.data!.stream.listen(
          (c) => got += c.length,
          onDone: () {
            if (!done.isCompleted) done.complete();
          },
          onError: (_) {
            if (!done.isCompleted) done.complete();
          },
          cancelOnError: true,
        );
        await done.future;
        limit.cancel();
        final ms = sw.elapsedMilliseconds;
        _probeSpeed = got / 1000000 / (ms / 1000);
        _probeText =
            '상태 ${res.statusCode}, 첫 응답 ${ttfb}ms, '
            '${(got / 1048576).toStringAsFixed(2)}MB를 ${(ms / 1000).toStringAsFixed(1)}초 → '
            '${_probeSpeed!.toStringAsFixed(2)}MB/s';
      } else {
        _probeText = '상태 ${res.statusCode} (거부), 첫 응답 ${ttfb}ms';
      }
    } catch (e) {
      _probeText = '연결 실패: ${_short(e.toString(), 120)}';
    } finally {
      _probing = false;
      ev('서버 측정: $_probeText');
    }
  }

  static String _host(String? url) {
    if (url == null || url.isEmpty) return '-';
    try {
      // edl:// 등은 앞부분만
      final m = RegExp(r'https?://([^/;]+)').firstMatch(url);
      return m?.group(1) ?? url.substring(0, url.length.clamp(0, 40));
    } catch (_) {
      return '-';
    }
  }

  static String _short(String s, [int n = 80]) =>
      s.length <= n ? s : '${s.substring(0, n)}…';

  static String _mbps(int? bw) =>
      bw == null ? '?' : '${(bw / 1000000).toStringAsFixed(2)}Mbps';

  static String report() {
    final b = StringBuffer();
    try {
      final now = DateTime.now();
      b.writeln('[PiliPlus 한국어 재생 진단] ${now.toString().substring(0, 19)}');
      b.writeln(
        '앱 ${const String.fromEnvironment('pili.name')} · Android SDK ${DeviceUtils.sdkInt} · '
        '로그인 ${Accounts.main.isLogin ? '예' : '아니오'}',
      );
      b.writeln('영상: $_what');
      if (_verdict != null) b.writeln('판정: $_verdict');
      b.writeln(
        '설정: CDN ${VideoUtils.cdnService.name}'
        '${VideoUtils.disableAudioCDN ? '(오디오 제외)' : ''} · '
        '하드웨어 디코딩 ${Pref.enableHA ? Pref.hardwareDecoding : '끔'} · '
        '코덱 순서 ${Pref.preferCodecs.map((e) => e.name).join('>')} · '
        '버퍼 ${Pref.bufferSec}초/${Pref.bufferSize}MB',
      );
      b.writeln(
        '화질: $_qa · 코덱 $_codec · 영상 ${_mbps(_videoBw)} + 오디오 ${_mbps(_audioBw)} '
        '(필요 ${_needMBs.toStringAsFixed(2)}MB/s)',
      );
      b.writeln(
        '서버: 영상 ${_host(_videoUrl)} · 오디오 ${_host(_audioUrl)} · '
        '후보 영상 ${_videoAll.map(_host).join(', ')} / 오디오 ${_audioAll.map(_host).join(', ')}'
        '${_switches > 0 ? ' · 서버 바꿈 $_switches번' : ''}',
      );
      b.writeln('서버 측정: ${_probeText ?? '아직 안 함'}');
      final p = _prop;
      if (p != null) {
        String g(String k) {
          try {
            return p(k);
          } catch (_) {
            return '?';
          }
        }

        b.writeln(
          '플레이어: 디코더 ${g('hwdec-current')} · 버림 ${g('frame-drop-count')}/'
          '${g('decoder-frame-drop-count')} · 받는 속도 '
          '${_cacheSpeed()?.toStringAsFixed(2) ?? '?'}MB/s · '
          '미리 받은 ${g('demuxer-cache-duration')}초',
        );
      }
      b.writeln(
        '시간: 정보 ${_apiMs ?? '-'}ms · 첫 화면 ${_firstFrameMs ?? '-'}ms · '
        '로딩 $_bufCount번 합계 ${(_bufTotalMs / 1000).toStringAsFixed(1)}초',
      );
      b.writeln('탄막: ${KoDm.summary()}');
      b.writeln('번역: 최근 1분 요청 ${KoTr.requestsLastMinute}회 · 구글 ${KoTr.googleStatus}');
      if (_lastError != null) b.writeln('마지막 오류: $_lastError');
      b.writeln('— 기록 —');
      for (final l in _log) {
        b.writeln(l);
      }
      if (_mpv.isNotEmpty) {
        b.writeln('— 플레이어 경고 —');
        for (final l in _mpv) {
          b.writeln(l);
        }
      }
    } catch (e) {
      b.writeln('(보고서 만들기 오류: $e)');
    }
    return b.toString();
  }

  static Future<void> _changeCdn(BuildContext context) async {
    final res = await showDialog<CDNService>(
      context: context,
      builder: (context) => CdnSelectDialog(sample: _sample),
    );
    if (res == null) return;
    VideoUtils.cdnService = res;
    await GStorage.setting.put(SettingBoxKey.CDNService, res.name);
    ev('CDN을 ${res.name}(으)로 바꿈');
    SmartDialog.showToast('CDN: ${res.desc} — 영상을 다시 불러와요');
    _reload?.call();
  }

  // ── 해결 방법 ──
  static List<_Fix> _order(KoTrouble k) => switch (k) {
    KoTrouble.refused => const [_Fix.server, _Fix.reload, _Fix.cdn, _Fix.quality],
    KoTrouble.slow => const [_Fix.quality, _Fix.server, _Fix.cdn, _Fix.reload],
    KoTrouble.device => const [_Fix.avc, _Fix.quality, _Fix.reload],
    _ => const [_Fix.reload, _Fix.server, _Fix.quality, _Fix.cdn],
  };

  static (IconData, String, String) _label(_Fix f) => switch (f) {
    _Fix.reload => (Icons.refresh, '다시 불러오기', '보던 곳부터 다시 이어져요. 잃는 건 없어요.'),
    _Fix.server => (Icons.swap_horiz, '다른 서버로 바꾸기', '같은 영상을 다른 곳에서 받아요. 화질은 그대로예요.'),
    _Fix.quality => (Icons.hd_outlined, '화질 한 단계 낮추기', '받는 양이 줄어서 덜 끊겨요. 지금: ${_qa ?? '모름'}'),
    _Fix.avc => (Icons.memory, '가벼운 재생 방식으로 바꾸기', '화질은 거의 같고 폰이 덜 힘들어해요.'),
    _Fix.cdn => (Icons.speed, '서버 직접 고르기', '서버마다 속도를 재서 보여줘요. 숫자가 큰 것을 고르면 돼요.'),
  };

  static bool get _hasNextServer {
    final now = _host(_videoUrl);
    return _switch != null &&
        _videoAll.any((u) => _host(u) != now && !_tried.contains(u));
  }

  // 아직 안 써본 다른 서버로 직접 바꾸기. 없으면 false
  static bool _nextServer() {
    final sw = _switch;
    final now = _host(_videoUrl);
    if (sw == null) return false;
    for (final u in _videoAll) {
      if (_host(u) == now || _tried.contains(u)) continue;
      _tried.add(u);
      _videoUrl = u;
      _openAt = null;
      _firstFrameMs = null;
      ev('직접 서버 바꾸기 → ${_host(u)}');
      // 소리도 같은 서버 것이 있으면 같이 바꿈
      for (final a in _audioAll) {
        if (_host(a) == _host(u)) {
          _audioUrl = a;
          sw(true, a).whenComplete(() => sw(false, u));
          return true;
        }
      }
      sw(false, u);
      return true;
    }
    return false;
  }

  static Future<void> _run(BuildContext context, _Fix f) async {
    _triedFix.add(f);
    _dismissed = false;
    void done(String msg) {
      problem.value = null;
      SmartDialog.showToast('$msg\n10초쯤 기다려 보세요');
    }

    switch (f) {
      case _Fix.reload:
        ev('직접 다시 불러오기');
        Navigator.of(context).pop();
        // 같은 주소를 다시 열면 또 거부당하므로, 영상 주소부터 새로 받음
        final r = _reload ?? _refresh;
        r?.call();
        done('다시 불러오고 있어요');
      case _Fix.server:
        if (_nextServer()) {
          Navigator.of(context).pop();
          done('다른 서버로 바꿨어요');
        } else {
          SmartDialog.showToast('바로 바꿀 서버가 더 없어요. 속도를 재서 골라 볼게요');
          await _run(context, _Fix.cdn);
        }
      case _Fix.quality:
        final q = _lowerQuality?.call();
        if (q == null) {
          SmartDialog.showToast('이미 가장 낮은 화질이에요. 다음 방법을 해 보세요');
        } else {
          ev('직접 화질 낮추기 → $q');
          Navigator.of(context).pop();
          done('화질을 $q(으)로 낮췄어요');
        }
      case _Fix.avc:
        if (_useAvc?.call() ?? false) {
          ev('직접 AVC로 바꾸기');
          Navigator.of(context).pop();
          done('재생 방식을 바꿨어요');
        } else {
          SmartDialog.showToast('이미 가장 가벼운 방식이에요. 화질을 낮춰 보세요');
        }
      case _Fix.cdn:
        await _changeCdn(context);
        if (context.mounted) Navigator.of(context).pop();
    }
  }

  static Future<void> showSheet(BuildContext context) {
    return showModalBottomSheet(
      context: context,
      useSafeArea: true,
      isScrollControlled: true,
      constraints: const BoxConstraints(maxWidth: 640),
      builder: (context) => StatefulBuilder(
        builder: (context, setState) {
          final cs = ColorScheme.of(context);
          final bad = _active;
          final kind = bad ? _kind : KoTrouble.unknown;
          // 바꿀 서버가 안 남았으면 그 항목은 빼고 보여줌
          final fixes = _order(
            kind,
          ).where((f) => f != _Fix.server || _hasNextServer).toList();
          // 아직 안 해 본 것 중 첫 번째를 추천
          final next = fixes.where((f) => !_triedFix.contains(f)).firstOrNull;
          return DraggableScrollableSheet(
            expand: false,
            initialChildSize: 0.75,
            maxChildSize: 0.95,
            builder: (context, sc) => ListView(
              controller: sc,
              padding: const EdgeInsets.fromLTRB(16, 16, 16, 24),
              children: [
                Text(
                  bad ? kind.title : '지금은 발견된 문제가 없어요',
                  style: Theme.of(context).textTheme.titleLarge,
                ),
                const SizedBox(height: 6),
                Text(bad ? kind.why : '그래도 영상이 이상하면 아래 순서대로 해 보세요.'),
                const SizedBox(height: 14),
                Text(
                  '위에서부터 하나씩 눌러 보세요',
                  style: TextStyle(fontWeight: FontWeight.bold, color: cs.primary),
                ),
                const SizedBox(height: 6),
                for (final (i, f) in fixes.indexed)
                  _FixTile(
                    number: i + 1,
                    label: _label(f),
                    recommended: f == next,
                    tried: _triedFix.contains(f),
                    onTap: () async {
                      await _run(context, f);
                      if (context.mounted) setState(() {});
                    },
                  ),
                const SizedBox(height: 8),
                Text(
                  '다 해 봐도 안 되면 아래 버튼으로 기록을 복사해서 Claude에게 붙여넣어 주세요.',
                  style: TextStyle(fontSize: 12.5, color: cs.outline),
                ),
                const SizedBox(height: 6),
                Align(
                  alignment: Alignment.centerLeft,
                  child: FilledButton.tonalIcon(
                    onPressed: () => Utils.copyText(report(), toastText: '기록을 복사했어요'),
                    icon: const Icon(Icons.copy, size: 18),
                    label: const Text('기록 복사하기'),
                  ),
                ),
                SwitchListTile(
                  contentPadding: EdgeInsets.zero,
                  title: const Text('영상 위에 문제 알림 띄우기'),
                  subtitle: const Text('꺼도 文A 버튼 → \'영상이 안 나와요\'로 이 창을 열 수 있어요'),
                  value: showBadge,
                  onChanged: (v) {
                    GStorage.setting.put(kShow, v);
                    if (!v) problem.value = null;
                    setState(() {});
                  },
                ),
                ExpansionTile(
                  tilePadding: EdgeInsets.zero,
                  title: const Text('자세한 기록 (몰라도 돼요)'),
                  children: [
                    SelectableText(
                      report(),
                      style: const TextStyle(
                        fontSize: 11.5,
                        fontFamily: 'monospace',
                        height: 1.4,
                      ),
                    ),
                  ],
                ),
              ],
            ),
          );
        },
      ),
    );
  }
}

class _FixTile extends StatelessWidget {
  const _FixTile({
    required this.number,
    required this.label,
    required this.recommended,
    required this.tried,
    required this.onTap,
  });

  final int number;
  final (IconData, String, String) label;
  final bool recommended;
  final bool tried;
  final VoidCallback onTap;

  @override
  Widget build(BuildContext context) {
    final cs = ColorScheme.of(context);
    final (icon, title, sub) = label;
    return Padding(
      padding: const EdgeInsets.only(bottom: 8),
      child: Material(
        color: recommended ? cs.primaryContainer : cs.surfaceContainerHighest,
        borderRadius: BorderRadius.circular(12),
        clipBehavior: Clip.antiAlias,
        child: ListTile(
          leading: Icon(icon, color: recommended ? cs.onPrimaryContainer : null),
          title: Text(
            '$number. $title',
            style: const TextStyle(fontWeight: FontWeight.w600),
          ),
          subtitle: Text(sub),
          trailing: tried
              ? const Text('해 봤음')
              : recommended
              ? const Text('추천')
              : null,
          onTap: onTap,
        ),
      ),
    );
  }
}

// 플레이어 위쪽에 작게 뜨는 알림. '해결 방법'은 안내 창, ✕ 는 이 영상에서 숨기기.
class KoDiagBadge extends StatelessWidget {
  const KoDiagBadge({super.key});

  @override
  Widget build(BuildContext context) {
    return ValueListenableBuilder<KoTrouble?>(
      valueListenable: KoDiag.problem,
      builder: (context, p, _) {
        if (p == null || !KoDiag.showBadge) return const SizedBox.shrink();
        const style = TextStyle(color: Colors.white, fontSize: 12.5);
        return Align(
          alignment: Alignment.topCenter,
          child: Padding(
            padding: const EdgeInsets.only(top: 46, left: 12, right: 12),
            child: Material(
              color: Colors.black.withValues(alpha: 0.72),
              borderRadius: BorderRadius.circular(20),
              clipBehavior: Clip.antiAlias,
              child: Row(
                mainAxisSize: MainAxisSize.min,
                children: [
                  const SizedBox(width: 14),
                  Flexible(
                    child: Text(
                      p.title,
                      maxLines: 1,
                      overflow: TextOverflow.ellipsis,
                      style: style,
                    ),
                  ),
                  if (p != KoTrouble.switching)
                    InkWell(
                      onTap: () => KoDiag.showSheet(context),
                      child: const Padding(
                        padding: EdgeInsets.symmetric(horizontal: 10, vertical: 11),
                        child: Text(
                          '해결 방법',
                          style: TextStyle(
                            color: Colors.orangeAccent,
                            fontSize: 12.5,
                            fontWeight: FontWeight.bold,
                          ),
                        ),
                      ),
                    ),
                  const InkWell(
                    onTap: KoDiag.dismiss,
                    child: Padding(
                      padding: EdgeInsets.fromLTRB(8, 10, 13, 10),
                      child: Icon(
                        Icons.close,
                        size: 19,
                        color: Colors.white,
                        semanticLabel: '알림 닫기',
                      ),
                    ),
                  ),
                ],
              ),
            ),
          ),
        );
      },
    );
  }
}
