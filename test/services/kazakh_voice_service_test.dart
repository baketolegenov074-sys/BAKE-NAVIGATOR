import 'package:flutter_test/flutter_test.dart';
import 'package:bake_navigator/services/kazakh_voice_service.dart';

void main() {
  group('Navigation prompt deduplication', () {
    test('does not repeat a stage for the same maneuver after reroute', () {
      final tracker = NavigationPromptTracker();
      expect(tracker.shouldAnnounce('turn|right|42.34170|69.59010', 1), isTrue);
      expect(tracker.shouldAnnounce('turn|right|42.34170|69.59010', 1), isFalse);
      expect(tracker.shouldAnnounce('turn|right|42.34170|69.59010', 2), isTrue);
      expect(tracker.shouldAnnounce('turn|right|42.34170|69.59010', 2), isFalse);
    });

    test('allows a different maneuver and a new navigation session', () {
      final tracker = NavigationPromptTracker();
      expect(tracker.shouldAnnounce('turn|right|42.34170|69.59010', 1), isTrue);
      expect(tracker.shouldAnnounce('turn|left|42.34200|69.59100', 1), isTrue);
      tracker.clear();
      expect(tracker.shouldAnnounce('turn|right|42.34170|69.59010', 1), isTrue);
    });
  });

  group('Kazakh navigation distance clips', () {
    final voice = KazakhVoiceService();

    test('announces exactly 100 metres before a right turn', () {
      expect(
        voice.navigationStepClipIds(
          type: 'turn',
          modifier: 'right',
          exit: 0,
          distanceMeters: 100,
        ),
        <int>[135, 149],
      );
    });

    test('announces exactly 100 metres before a left turn', () {
      expect(
        voice.navigationStepClipIds(
          type: 'turn',
          modifier: 'left',
          exit: 0,
          distanceMeters: 100,
        ),
        <int>[135, 150],
      );
    });

    test('uses the recorded 300-metre right-turn phrase', () {
      expect(
        voice.navigationStepClipIds(
          type: 'turn',
          modifier: 'right',
          exit: 0,
          distanceMeters: 300,
        ),
        <int>[25],
      );
    });

    test('uses the recorded 300-metre left-turn phrase', () {
      expect(
        voice.navigationStepClipIds(
          type: 'turn',
          modifier: 'left',
          exit: 0,
          distanceMeters: 300,
        ),
        <int>[26],
      );
    });
  });
}
