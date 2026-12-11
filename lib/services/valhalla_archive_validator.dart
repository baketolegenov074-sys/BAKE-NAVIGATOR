import 'dart:io';

import 'package:crypto/crypto.dart';

const String expectedShymkentValhallaSha256 =
    '0e6ecc9594d287c7b01d34e00a515991bf43f404c67a63b5998c969b74abbf59';

/// Streams the archive through SHA-256 without loading the full file in memory.
Future<bool> hasValidShymkentValhallaSha256(
  File archive, {
  String expectedSha256 = expectedShymkentValhallaSha256,
}) async {
  if (!await archive.exists()) return false;
  final digest = await sha256.bind(archive.openRead()).first;
  return digest.toString() == expectedSha256.toLowerCase();
}
