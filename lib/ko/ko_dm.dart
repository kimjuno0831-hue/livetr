// 탄막 진단: 탄막이 안 보일 때 어디서 막혔는지 세어 두고, 이유를 쉬운 말로 알려주고 한 번에 되돌림.
import 'package:PiliPlus/ko/ko_translate.dart';
import 'package:PiliPlus/plugin/pl_player/controller.dart';
import 'package:PiliPlus/plugin/pl_player/utils/danmaku_options.dart';
import 'package:PiliPlus/utils/storage.dart';
import 'package:PiliPlus/utils/storage_key.dart';
import 'package:flutter_smart_dialog/flutter_smart_dialog.dart';
import 'package:material_ui/material_ui.dart';

abstract final class KoDm {
  static PlPlayerController? _ctr;
  static int _views = 0;

  static int received = 0; // 서버에서 받은 수
  static int filtered = 0; // 차단 규칙에 걸린 수
  static int shown = 0; // 화면에 내보낸 수
  static int hidden = 0; // 번역이 안 돼서 숨긴 수
  static int light = 0; // 필터 등급 때문에 숨긴 수
  static int fails = 0; // 못 받은 횟수
  static String? lastFail;
  static String? lastError;

  static void begin(PlPlayerController ctr) {
    _ctr = ctr;
    _views++;
    received = filtered = shown = hidden = light = fails = 0;
    lastFail = lastError = null;
  }

  static void end(PlPlayerController ctr) {
    // 다음 영상 화면이 먼저 열리고 이전 화면이 닫히므로, 다 닫혔을 때만 비움
    if (--_views <= 0) {
      _views = 0;
      _ctr = null;
    }
  }

  // 지금 탄막을 막고 있는 이유들 (이유, 되돌리는 방법)
  static List<(String, Future<void> Function()?)> reasons() {
    final ctr = _ctr;
    if (ctr == null) return [('영상을 틀어 놓은 상태에서 확인할 수 있어요.', null)];
    final res = <(String, Future<void> Function()?)>[];
    if (!ctr.enableShowDanmaku.value) {
      res.add((
        '탄막이 꺼져 있어요.',
        () async {
          ctr.enableShowDanmaku.value = true;
          await GStorage.setting.put(SettingBoxKey.enableShowDanmaku, true);
        },
      ));
    }
    if (ctr.danmakuOpacity.value < 0.2) {
      res.add((
        '탄막이 거의 투명하게 설정돼 있어요 (진하기 ${(ctr.danmakuOpacity.value * 100).round()}%).',
        () async {
          ctr.danmakuOpacity.value = 1;
          await GStorage.setting.put(SettingBoxKey.danmakuOpacity, 1.0);
        },
      ));
    }
    if (DanmakuOptions.danmakuShowArea < 0.1) {
      res.add((
        '탄막이 나올 자리가 거의 없게 설정돼 있어요.',
        () async => DanmakuOptions.danmakuShowArea = 0.5,
      ));
    }
    if (DanmakuOptions.blockTypes.contains(2)) {
      res.add((
        '흘러가는 탄막을 숨기도록 설정돼 있어요.',
        () async => DanmakuOptions.blockTypes.remove(2),
      ));
    }
    if (light > 0 && light > shown) {
      res.add((
        '필터 등급(${DanmakuOptions.danmakuWeight}) 때문에 $light개가 숨겨졌어요.',
        () async => DanmakuOptions.danmakuWeight = 0,
      ));
    }
    if (hidden > 0 && hidden > shown) {
      res.add((
        '\'번역 안 된 탄막은 숨기기\'가 켜져 있는데 번역이 늦어서 $hidden개가 숨겨졌어요.',
        () => GStorage.setting.put(KoTr.kDmHide, false),
      ));
    }
    if (filtered > 0 && filtered > received ~/ 2) {
      res.add(('차단 단어·규칙에 걸려서 $filtered개가 빠졌어요. 설정 → 탄막 설정에서 규칙을 확인해 보세요.', null));
    }
    if (received == 0) {
      res.add((
        fails > 0
            ? '탄막 서버에서 탄막을 못 받았어요 ($fails번 실패${lastFail == null ? '' : ': $lastFail'}). 몇 초마다 다시 시도하고 있어요.'
            : '아직 받은 탄막이 없어요. 이 영상에 탄막이 없거나 방금 튼 영상일 수 있어요.',
        null,
      ));
    }
    if (lastError != null) res.add(('탄막을 그리다가 오류가 났어요: $lastError', null));
    return res;
  }

  static String summary() =>
      '받음 $received · 화면에 나옴 $shown · 번역 대기로 숨김 $hidden · '
      '등급으로 숨김 $light · 규칙으로 뺌 $filtered · 받기 실패 $fails'
      '${lastFail == null ? '' : ' ($lastFail)'}${lastError == null ? '' : ' · 오류 $lastError'}'
      ' · 켜짐 ${_ctr?.enableShowDanmaku.value ?? '-'} · 진하기 ${_ctr?.danmakuOpacity.value ?? '-'}'
      ' · 영역 ${DanmakuOptions.danmakuShowArea} · 등급 ${DanmakuOptions.danmakuWeight}'
      ' · 숨기는 종류 ${DanmakuOptions.blockTypes.join(',')}';

  static Future<void> _fixAll(List<(String, Future<void> Function()?)> rs) async {
    for (final r in rs) {
      await r.$2?.call();
    }
    final ctr = _ctr;
    if (ctr != null) {
      await DanmakuOptions.save(ctr.danmakuOpacity.value);
      final dc = ctr.danmakuController;
      dc?.updateOption(
        DanmakuOptions.get(
          notFullscreen: !ctr.isFullScreen.value,
          speed: ctr.playbackSpeed,
        ),
      );
    }
    shown = hidden = light = 0;
    SmartDialog.showToast('탄막이 보이게 바꿨어요. 다음 탄막부터 나와요');
  }

  // '탄막이 안 보여요' 창
  static Future<void> showSheet(BuildContext context) {
    return showModalBottomSheet(
      context: context,
      useSafeArea: true,
      isScrollControlled: true,
      constraints: const BoxConstraints(maxWidth: 640),
      builder: (context) {
        final cs = ColorScheme.of(context);
        final rs = reasons();
        final canFix = rs.any((r) => r.$2 != null);
        return SingleChildScrollView(
          padding: const EdgeInsets.fromLTRB(16, 16, 16, 24),
          child: Column(
            mainAxisSize: MainAxisSize.min,
            crossAxisAlignment: CrossAxisAlignment.stretch,
            children: [
              Text('탄막이 안 보일 때', style: Theme.of(context).textTheme.titleMedium),
              const SizedBox(height: 8),
              if (rs.isEmpty)
                Text('막힌 곳이 없어요. 지금까지 탄막 $shown개가 화면에 나왔어요.')
              else
                for (final r in rs)
                  Padding(
                    padding: const EdgeInsets.only(bottom: 6),
                    child: Text('• ${r.$1}'),
                  ),
              const SizedBox(height: 10),
              if (canFix)
                FilledButton.icon(
                  onPressed: () {
                    Navigator.of(context).pop();
                    _fixAll(rs);
                  },
                  icon: const Icon(Icons.visibility, size: 18),
                  label: const Text('탄막 보이게 바꾸기'),
                ),
              const SizedBox(height: 8),
              Text(summary(), style: TextStyle(fontSize: 11.5, color: cs.outline)),
            ],
          ),
        );
      },
    );
  }
}
