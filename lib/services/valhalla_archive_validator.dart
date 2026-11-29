import 'dart:io';

import 'package:crypto/crypto.dart';

/// Streams the archive through SHA-256 without loading the full file in memory.
/// The expected digest must come from the current GitHub Release metadata.
Future<bool> hasValidShymkentValhallaSha256(
  File archive, {
  required String expectedSha256,
}) async {
  if (!await archive.exists()) return false;
  if (!RegExp(r'^[a-fA-F0-9]{64}$').hasMatch(expectedSha256)) return false;
  final digest = await sha256.bind(archive.openRead()).first;
  return digest.toString() == expectedSha256.toLowerCase();
}
