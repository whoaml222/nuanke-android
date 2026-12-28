# Releasing

The stable update chain depends on one private release-signing key. Never commit or upload the key. 暖刻 uses local-only signing so the keystore and password stay on the maintainer's computer.

## Local signing

Version 1.0 uses a new application ID (`com.nuanke.focus.stable`) and signing identity. Keep older releases available. The local scripts expect a private PKCS12 file under the current account's local application data directory, with a Windows DPAPI protected password. Never place these files in the repository.

```powershell
$env:JAVA_HOME='path-to-jdk-21'
./scripts/build-release.ps1
```

Back up the keystore and its password securely. Losing them means future APKs cannot update existing installations; leaking them means an attacker could sign a malicious update.

If compilation runs under a different Windows identity, it cannot decrypt the DPAPI password. Build an unsigned Release in that context, then run `scripts/sign-apk.ps1 -UnsignedApk <unsigned.apk> -OutputApk <new-signed.apk> -ApkSigner <Android-SDK-apksigner.bat>` under the original signing identity. This separates compilation from signing without transferring plaintext passwords or changing the signing key. Always complete tests/lint and verify the certificate before publishing.

## Publish a release

After the local build and signature checks succeed, publish only these generated files from the ignored `dist/` directory:

- `nuanke-vX.Y.Z.apk`
- `nuanke-vX.Y.Z.apk.sha256`

Create an immutable public GitHub Release with the matching `vX.Y.Z` tag. Never upload `.local-signing/`, the keystore, its password, or an unencrypted backup. The repository CI runs source tests and lint only; release signing deliberately remains local.
