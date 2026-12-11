import 'package:flutter_test/flutter_test.dart';
import 'package:bake_navigator/services/kazakh_voice_service.dart';

void main() {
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
