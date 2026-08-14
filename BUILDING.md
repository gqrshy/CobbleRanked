# Building CobbleRanked

CobbleRanked is source-available proprietary software. This public repository
is intentionally not a complete, reproducible build distribution.

Official builds require licensed private Gashi Studios components, including
the CobbleRanked Private Core, GashiLibs, MailLib, and an approved shaded
dependency artifact. Those inputs are not publicly available. An unmodified
public checkout therefore cannot produce a CobbleRanked release JAR.

Official binaries are distributed only through Gashi Studios' authorized
channels. Public source access does not grant permission to redistribute,
resell, or publish builds. See [LICENSE](LICENSE) for the applicable terms.

Authorized purchasers or contributors who need build access should contact
Gashi Studios at gashistudios.llc@gmail.com.

## Customer-specific releases

Every distributed JAR must contain a signed, opaque customer ID and a unique
build ID. The signature prevents those values from being replaced without the
Gashi Studios signing key. It does not use a hardware ID or contact an online
license server.

Authorized maintainers must first initialize the private submodule:

```powershell
git submodule update --init --recursive
```

Authorized maintainers create a release with:

```powershell
.\scripts\build-customer-release.ps1 -CustomerId "customer-identifier"
```

The script:

- refuses to run while another Java process is active;
- uses `--no-daemon`, disables parallel execution, and uses one Gradle worker;
- creates a new build ID and signed release identity;
- writes the JAR and a SHA-256 release record under `release-output/`;
- confirms that no Java process remains after the build.

The signing key is read from
`.secrets/cobbleranked-watermark-private.pk8` by default. Back it up in a
secure password manager or secrets vault. Never commit or share it.

Server owners can inspect the embedded identity with
`/rankedadmin buildinfo` or in the server startup log.

## Maintainer note

Keep private components outside the public repository history. The Private
Core is referenced as a private Git submodule. When the approved shaded
artifact is updated, its SHA-256 fingerprint in `settings.gradle.kts` must be
updated in the same private release preparation change.
