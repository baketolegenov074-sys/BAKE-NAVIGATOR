import 'package:flutter_test/flutter_test.dart';
import 'package:bake_navigator/services/kazakh_voice_service.dart';

void main() {
  group('Kazakh navigation distance clips', () {
    final voice = KazakhVoiceService();

    test('announces exactly 150 metres before a right turn', () {
      expect(
        voice.navigationStepClipIds(
          type: 'turn',
          modifier: 'right',
          exit: 0,
          distanceMeters: 150,
        ),
        <int>[135, 130, 149],
      );
    });

    test('announces exactly 150 metres before a left turn', () {
      expect(
        voice.navigationStepClipIds(
          type: 'turn',
          modifier: 'left',
          exit: 0,
          distanceMeters: 150,
        ),
        <int>[135, 130, 150],
      );
    });

    test('keeps 300 metres distinct from 150 metres', () {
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

    test('builds the 500-metre prompt from Kazakh number clips', () {
      expect(
        voice.navigationStepClipIds(
          type: 'turn',
          modifier: 'right',
          exit: 0,
          distanceMeters: 500,
        ),
        <int>[139, 149],
      );
    });
  });
}
