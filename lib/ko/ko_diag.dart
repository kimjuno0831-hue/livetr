// 재생 진단: 영상 하나를 열 때마다 무슨 일이 있었는지 기록하고,
// 문제가 생기면 원인을 짐작해서 플레이어 위에 바로 보여줌.
// 플레이어 위 '재생 문제' 표시나 번역 빠른 설정(文A) → '재생 진단'에서 자세히 볼 수 있음.
import 'dart:async';

import 'package:PiliPlus/http/browser_ua.dart';
import 'package:PiliPlus/http/constants.dart';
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

abstract final class KoDiag {
  // 플레이어 위에 띄울 짧은 문제 설명 (없으면 null)
  static final ValueNotifier<String?> problem = ValueNotifier(null);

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
  static Timer? _clearTimer;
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
  }) {
    try {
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
      _watch?.cancel();
      _clearTimer?.cancel();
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
      _setProblem('영상 정보를 못 받음: ${_short(err ?? '')}');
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
    if (_firstFrameMs == null && _openAt != null && pos.inMilliseconds > 0) {
      _firstFrameMs = _ms - _openAt!;
      ev('첫 화면 (열고 나서 ${_firstFrameMs}ms)');
    }
  }

  static Timer? _bufTimer;

  static void onBuffering(bool buffering) {
    if (_openAt == null) return;
    if (buffering) {
      if (_bufStart != null) return;
      _bufStart = _ms;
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
      if (problem.value != null) {
        _clearTimer?.cancel();
        _clearTimer = Timer(const Duration(seconds: 20), () {
          if (_bufStart == null) problem.value = null;
        });
      }
    }
  }

  static void onError(String event) {
    final e = event.split('\n').first;
    _lastError = e;
    ev('오류: ${_short(e, 160)}');
    if (e.contains('403') || e.contains('Forbidden')) {
      _setProblem('영상 서버가 접근을 거부함 (403) — CDN을 바꿔보세요');
    } else if (e.startsWith('Could not open codec')) {
      _setProblem('이 기기에서 코덱을 못 엶 — 코덱 우선순위를 AVC로');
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
      problem.value =
          '${_host(failed)} 서버가 거부해서 ${_host(next)}(으)로 바꾸는 중…';
      _clearTimer?.cancel();
      _clearTimer = Timer(const Duration(seconds: 8), () {
        if (_firstFrameMs != null && _bufStart == null) problem.value = null;
      });
      _openAt = null;
      _firstFrameMs = null;
      sw(isAudio, next);
      return true;
    } catch (e) {
      ev('서버 바꾸기 실패: $e');
      return false;
    }
  }

  static void _setProblem(String p) {
    _verdict = p;
    _clearTimer?.cancel();
    problem.value = p;
  }

  // 문제가 생겼을 때: 지금 영상 주소를 직접 조금 받아보고 원인을 짐작
  static Future<void> _diagnose(String what) async {
    if (_verdict == null || problem.value == null) {
      problem.value = '$what · 원인 확인 중…';
    }
    await probe();
    _setProblem(_judge(what));
  }

  static double get _needMBs =>
      ((_videoBw ?? 0) + (_audioBw ?? 0)) / 8 / 1000000;

  static String _judge(String what) {
    if (!_apiOk && _apiErr != null) {
      return '영상 정보를 못 받음: ${_short(_apiErr!)}';
    }
    if (_saw403 && _firstFrameMs == null) {
      return '$what: 플레이어 요청만 서버가 거부함 (403, 앱에서 직접 받으면 정상) — CDN 비교·바꾸기';
    }
    final st = _probeStatus;
    if (st != null && st >= 400) {
      return '영상 서버가 거부함 ($st) — CDN을 바꿔보세요';
    }
    if (_probeSpeed == null) {
      return '$what: 영상 서버에 연결이 안 됨 — 인터넷 연결이나 CDN 확인';
    }
    final need = _needMBs;
    final sp = _probeSpeed!;
    final cache = _cacheSpeed();
    if (need > 0 && sp < need * 1.5) {
      return '$what: 영상 서버 속도가 느림 (${sp.toStringAsFixed(2)}MB/s, '
          '이 화질엔 ${need.toStringAsFixed(2)}MB/s 필요) — CDN 바꾸기나 화질 낮추기';
    }
    final drops = _drops();
    if (drops != null && drops > 30) {
      return '$what: 다운로드는 충분한데 기기가 영상을 늦게 풂 (프레임 $drops개 버림) — 코덱을 AVC로';
    }
    if (cache != null && need > 0 && cache < need && sp >= need * 1.5) {
      return '$what: 처음 연결은 빠른데 재생 중 받는 속도가 떨어짐 '
          '(${cache.toStringAsFixed(2)}MB/s) — CDN 바꾸기';
    }
    return '$what: 서버 속도는 충분 (${sp.toStringAsFixed(1)}MB/s) — 자세히 눌러서 기록 확인';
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

  static Future<void> showSheet(BuildContext context) {
    return showModalBottomSheet(
      context: context,
      useSafeArea: true,
      isScrollControlled: true,
      constraints: const BoxConstraints(maxWidth: 640),
      builder: (context) => StatefulBuilder(
        builder: (context, setState) {
          final cs = ColorScheme.of(context);
          final text = report();
          return DraggableScrollableSheet(
            expand: false,
            initialChildSize: 0.7,
            maxChildSize: 0.95,
            builder: (context, sc) => ListView(
              controller: sc,
              padding: const EdgeInsets.fromLTRB(16, 12, 16, 24),
              children: [
                Text('재생 진단', style: Theme.of(context).textTheme.titleMedium),
                const SizedBox(height: 6),
                Text(
                  _verdict ?? '지금 영상에서 발견된 문제가 없어요.',
                  style: TextStyle(color: _verdict == null ? cs.outline : cs.error),
                ),
                const SizedBox(height: 8),
                Wrap(
                  spacing: 8,
                  runSpacing: 4,
                  children: [
                    FilledButton.tonalIcon(
                      onPressed: () {
                        Utils.copyText(report(), toastText: '보고서를 복사했어요');
                      },
                      icon: const Icon(Icons.copy, size: 18),
                      label: const Text('보고서 복사'),
                    ),
                    OutlinedButton.icon(
                      onPressed: _probing
                          ? null
                          : () async {
                              setState(() {});
                              await probe();
                              if (context.mounted) setState(() {});
                            },
                      icon: const Icon(Icons.speed, size: 18),
                      label: const Text('서버 속도 재기'),
                    ),
                    OutlinedButton.icon(
                      onPressed: () async {
                        await _changeCdn(context);
                        if (context.mounted) Navigator.of(context).pop();
                      },
                      icon: const Icon(Icons.dns_outlined, size: 18),
                      label: const Text('CDN 비교·바꾸기'),
                    ),
                    OutlinedButton.icon(
                      onPressed: () {
                        ev('직접 다시 불러오기');
                        _refresh?.call();
                        Navigator.of(context).pop();
                      },
                      icon: const Icon(Icons.refresh, size: 18),
                      label: const Text('다시 불러오기'),
                    ),
                  ],
                ),
                const SizedBox(height: 10),
                Text(
                  '문제가 계속되면 \'보고서 복사\'를 눌러 Claude에게 붙여넣어 주세요.',
                  style: TextStyle(fontSize: 12, color: cs.outline),
                ),
                const SizedBox(height: 8),
                SelectableText(
                  text,
                  style: const TextStyle(fontSize: 11.5, fontFamily: 'monospace', height: 1.4),
                ),
              ],
            ),
          );
        },
      ),
    );
  }
}

// 플레이어 위에 뜨는 '재생 문제' 표시. 누르면 진단 창.
class KoDiagBadge extends StatelessWidget {
  const KoDiagBadge({super.key});

  @override
  Widget build(BuildContext context) {
    return ValueListenableBuilder<String?>(
      valueListenable: KoDiag.problem,
      builder: (context, p, _) {
        if (p == null) return const SizedBox.shrink();
        return Align(
          alignment: Alignment.topCenter,
          child: Padding(
            padding: const EdgeInsets.only(top: 46, left: 12, right: 12),
            child: GestureDetector(
              onTap: () => KoDiag.showSheet(context),
              child: Container(
                padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 6),
                decoration: BoxDecoration(
                  color: Colors.black.withValues(alpha: 0.72),
                  borderRadius: BorderRadius.circular(8),
                  border: Border.all(color: Colors.orangeAccent.withValues(alpha: 0.8)),
                ),
                child: Text(
                  '⚠ $p  · 자세히',
                  maxLines: 3,
                  overflow: TextOverflow.ellipsis,
                  style: const TextStyle(color: Colors.white, fontSize: 12, height: 1.35),
                ),
              ),
            ),
          ),
        );
      },
    );
  }
}
