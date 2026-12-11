import 'dart:async';

import 'package:flutter/foundation.dart';
import 'package:flutter/services.dart';

/// Tracks each maneuver's spoken distance stages across GPS callbacks and reroutes.
class NavigationPromptTracker {
  final Map<String, int> _announcedStages = <String, int>{};

  bool shouldAnnounce(String maneuverKey, int stage) {
    if (stage <= 0 || stage <= (_announcedStages[maneuverKey] ?? 0)) {
      return false;
    }
    _announcedStages[maneuverKey] = stage;
    return true;
  }

  void markAnnounced(String maneuverKey, int stage) {
    if (stage > (_announcedStages[maneuverKey] ?? 0)) {
      _announcedStages[maneuverKey] = stage;
    }
  }

  void clear() => _announcedStages.clear();
}

/// Plays bundled Kazakh navigation recordings without Android system TTS.
class KazakhVoiceService {
  static const MethodChannel _channel =
      MethodChannel('kz.bake.navigator/kazakh_voice');

  Future<void> _queue = Future<void>.value();
  int _generation = 0;

  Future<void> playClip(int id) => playClips(<int>[id]);

  Future<void> playClips(List<int> ids) {
    if (ids.isEmpty) return Future<void>.value();
    final generation = _generation;
    final completion = Completer<void>();
    _queue = _queue.catchError((Object _) {}).then((_) async {
      try {
        if (generation != _generation) return;
        await _channel.invokeMethod<void>('playClips', ids);
      } on PlatformException catch (error) {
        debugPrint('BAKE Kazakh WAV playback failed: $error');
      } catch (error) {
        debugPrint('BAKE Kazakh WAV playback error: $error');
      } finally {
        if (!completion.isCompleted) completion.complete();
      }
    });
    return completion.future;
  }

  Future<void> stop() async {
    _generation++;
    try {
      await _channel.invokeMethod<void>('stop');
    } catch (error) {
      debugPrint('BAKE Kazakh WAV stop failed: $error');
    }
  }

  Future<void> setVolume(double value) async {
    try {
      await _channel.invokeMethod<void>('setVolume', <String, Object>{
        'volume': value.clamp(0.0, 1.0),
      });
    } catch (error) {
      debugPrint('BAKE Kazakh WAV volume failed: $error');
    }
  }

  Future<void> setRate(double value) async {
    final speed = (0.8 + (value.clamp(0.25, 0.75) - 0.25) * 0.8)
        .clamp(0.8, 1.2);
    try {
      await _channel.invokeMethod<void>('setRate', <String, Object>{
        'rate': speed,
      });
    } catch (error) {
      debugPrint('BAKE Kazakh WAV rate failed: $error');
    }
  }

  Future<void> speakMessage(String text) {
    final value = text.toLowerCase();
    if (value.contains('дауысты тексеру')) return playClip(6);
    if (value.contains('бағыттан ауытқыдыңыз')) {
      return playClips(<int>[41, 39, 40]);
    }
    if (value.contains('межелі жерге жеттіңіз')) return playClip(49);
    if (value.contains('маршрут құрылды')) return playClip(38);
    if (value.contains('камера')) {
      if (value.contains('50 метр')) return playClip(67);
      if (value.contains('100 метр')) return playClip(66);
      return playClip(65);
    }
    // Keep all warning categories on the bundled Kazakh WAV path. Never
    // pass an unmapped Kazakh warning to Android TTS (which may speak English).
    if (value.contains('бағдаршам')) return playClip(59);
    if (value.contains('күрт бұрылыс')) return playClip(57);
    if (value.contains('қауіпсіз арақашықтық')) return playClip(54);
    if (value.contains('қауіпсіз жылдамдық')) return playClip(53);
    if (value.contains('жылдамдықты төмендет')) return playClip(51);
    if (value.contains('жол тарылып')) return playClip(76);
    if (value.contains('жол тайғақ')) return playClip(78);
    if (value.contains('су басқан')) return playClip(79);
    if (value.contains('жаяу жүргіншілер өткелі')) return playClip(58);
    if (value.contains('мектеп')) {
      return playClips(value.contains('азайтыңыз')
          ? <int>[55, 50]
          : <int>[55]);
    }
    if (value.contains('жөндеу')) return playClip(60);
    if (value.contains('жол-көлік оқиғасы') || value.contains('апат')) {
      return playClip(61);
    }
    if (value.contains('кептеліс')) return playClip(62);
    if (value.contains('кедергі')) return playClip(63);
    if (value.contains('жол жабық')) return playClip(74);
    if (value.contains('қауіпті')) return playClip(56);
    if (value.contains('жылдамдықты асыру')) return playClips(<int>[55, 50]);
    if (value.contains('жылдамдық')) return playClip(50);
    return Future<void>.value();
  }

  Future<void> speakNavigationStep({
    required String type,
    required String modifier,
    required int exit,
    required int distanceMeters,
  }) {
    return playClips(navigationStepClipIds(
      type: type,
      modifier: modifier,
      exit: exit,
      distanceMeters: distanceMeters,
    ));
  }

  List<int> navigationStepClipIds({
    required String type,
    required String modifier,
    required int exit,
    required int distanceMeters,
  }) {
    final normalizedType = type.toLowerCase().trim();
    final normalizedModifier = modifier.toLowerCase().trim();
    final directionId = switch (normalizedModifier) {
      'left' || 'sharp left' => 10,
      'right' || 'sharp right' => 9,
      'slight left' => 12,
      'slight right' => 11,
      'straight' => 8,
      'uturn' || 'uturn left' || 'uturn right' => 15,
      _ => 8,
    };

    final immediate = distanceMeters <= 35;
    if (normalizedType == 'arrive') return <int>[immediate ? 49 : 48];

    if (immediate) {
      if (normalizedType.contains('roundabout') || normalizedType == 'rotary') {
        return <int>[exit == 2 ? 22 : 21];
      }
      if (normalizedType == 'exit roundabout' || normalizedType == 'exit rotary') {
        return <int>[exit == 2 ? 22 : 8];
      }
      if (normalizedModifier.contains('left')) return <int>[35];
      if (normalizedModifier.contains('right')) return <int>[34];
      return <int>[directionId];
    }

    final distance = ((distanceMeters + 5) ~/ 10) * 10;
    int? fixed;
    if (normalizedType == 'turn' || normalizedType == 'end of road') {
      if (distance == 300 && normalizedModifier == 'right') fixed = 25;
      if (distance == 300 && normalizedModifier == 'left') fixed = 26;
      if (distance == 200 && normalizedModifier == 'right') fixed = 27;
      if (distance == 200 && normalizedModifier == 'left') fixed = 28;
      // At 100 m, speak the direction as well as the distance.
      // The generic legacy clip 29 omitted left/right.

      if (distance == 50 && normalizedModifier == 'right') fixed = 30;
      if (distance == 50 && normalizedModifier == 'left') fixed = 31;
    } else if (normalizedType.contains('roundabout') || normalizedType == 'rotary') {
      fixed = exit == 2 ? 22 : 21;
    } else if (normalizedType == 'exit roundabout' || normalizedType == 'exit rotary') {
      fixed = exit == 2 ? 22 : 8;
    } else if (normalizedType == 'fork' && normalizedModifier == 'straight') {
      fixed = 16;
    } else if (normalizedType == 'merge' && normalizedModifier.contains('right')) {
      fixed = 17;
    } else if (normalizedType == 'merge' && normalizedModifier.contains('left')) {
      fixed = 18;
    } else if (normalizedType == 'on ramp' || normalizedType == 'off ramp') {
      fixed = normalizedModifier.contains('left') ? 14 : 13;
    } else if (normalizedType == 'new name' || normalizedType == 'continue' || normalizedType == 'depart') {
      fixed = 8;
    }
    if (fixed != null) return <int>[fixed];

    if (normalizedType == 'turn' || normalizedType == 'end of road' ||
        normalizedType == 'fork') {
      final suffix = normalizedModifier.contains('left')
          ? 150
          : normalizedModifier.contains('right')
              ? 149
              : 151;
      return <int>[...numberClipIds(distance.clamp(0, 10000).toInt()), suffix];
    }
    return <int>[directionId];
  }

  List<int> numberClipIds(int value) {
    if (value == 0) return <int>[107];
    if (value == 10000) return <int>[148];
    var number = value;
    final ids = <int>[];
    if (number >= 1000) {
      final thousands = number ~/ 1000;
      ids.addAll(switch (thousands) {
        1 => <int>[144],
        2 => <int>[145],
        3 => <int>[146],
        5 => <int>[147],
        _ => <int>[...numberClipIds(thousands), 144],
      });
      number %= 1000;
    }
    const hundreds = <int, int>{
      100: 135, 200: 136, 300: 137, 400: 138, 500: 139,
      600: 140, 700: 141, 800: 142, 900: 143,
    };
    final hundred = (number ~/ 100) * 100;
    if (hundred > 0) ids.add(hundreds[hundred]!);
    number %= 100;
    const small = <int, int>{
      1: 108, 2: 109, 3: 110, 4: 111, 5: 112, 6: 113, 7: 114,
      8: 115, 9: 116, 10: 117, 11: 118, 12: 119, 13: 120, 14: 121,
      15: 122, 16: 123, 17: 124, 18: 125, 19: 126, 20: 127,
      30: 128, 40: 129, 50: 130, 60: 131, 70: 132, 80: 133, 90: 134,
    };
    if (number > 0) {
      if (small.containsKey(number)) {
        ids.add(small[number]!);
      } else {
        final tens = (number ~/ 10) * 10;
        if (tens > 0) ids.add(small[tens]!);
        final units = number % 10;
        if (units > 0) ids.add(small[units]!);
      }
    }
    return ids;
  }
}
