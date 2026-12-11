import 'dart:io';

import 'package:flutter_test/flutter_test.dart';
import 'package:bake_navigator/services/valhalla_archive_validator.dart';

void main() {
  group('Shymkent Valhalla archive checksum', () {
    late Directory directory;

    setUp(() async {
      directory = await Directory.systemTemp.createTemp('bake-valhalla-test-');
    });

    tearDown(() async {
      if (await directory.exists()) await directory.delete(recursive: true);
    });

    test('accepts an archive matching the supplied SHA-256', () async {
      final archive = File('${directory.path}/archive.tar');
      await archive.writeAsString('abc');
      expect(
        await hasValidShymkentValhallaSha256(
          archive,
          expectedSha256: 'ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad',
        ),
        isTrue,
      );
    });

    test('rejects an archive with a different SHA-256', () async {
      final archive = File('${directory.path}/archive.tar');
      await archive.writeAsString('not the archive');
      expect(
        await hasValidShymkentValhallaSha256(
          archive,
          expectedSha256: 'ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad',
        ),
        isFalse,
      );
    });

    test('rejects a missing archive', () async {
      final archive = File('${directory.path}/missing.tar');
      expect(await hasValidShymkentValhallaSha256(archive), isFalse);
    });
  });
}
