# Code signing policy

Free code signing provided by [SignPath.io](https://about.signpath.io), certificate by [SignPath Foundation](https://signpath.org)

Windows releases are also signed with a [Certum Open Source Code Signing](https://shop.certum.eu/open-source-code-signing-on-simplysign.html)
certificate issued to the project's developer by [Certum](https://www.certum.eu/en/).

## What is signed

Only the Windows releases of Xtreme Download Manager are signed. The macOS, Linux and source releases are not covered by these
certificates.

Every signed file is built by GitHub Actions from the source code in this
repository ([subhra74/xdm](https://github.com/subhra74/xdm)). Nothing built on a developer's machine is signed. Third-party components bundled in the installer (the Java runtime and
libraries) are not signed with these certificates; files that come signed by their vendors keep those signatures.

### SignPath Foundation certificate

The Windows installers (`.msi`) built by the [Binaries](.github/workflows/binaries.yml) workflow are signed through SignPath.

### Certum certificate

- **What:** the Windows installers (`.msi`), the `xdm-app.exe` launcher, and XDM's own native libraries inside them
  (`xdmtorrent.dll`, and the TLS library's `conscrypt_openjdk_jni-windows-x86_64.dll` on x64).
- **Built by:** the [Binaries (Certum)](.github/workflows/binaries-certum.yml) workflow, from a commit in this repository.
- **Signed by:** an approver, by hand, after the build. The signing key is kept on Certum's SimplySign cloud service and is
  never stored in this repository or in CI. Every signature carries an RFC 3161 timestamp from Certum.
- **Released by:** the [Release (Certum)](.github/workflows/certum-release.yml) workflow. Before anything is released it
  checks that each MSI is signed by the certificate pinned in [`packaging/certum/signed.lock`](packaging/certum/signed.lock),
  has a timestamp, and contains exactly the same files as the MSI the build produced.
- **Certificate:** issued by Certum Code Signing 2021 CA, SHA-1 thumbprint `325CEB289804077D92488EFEA9BC995455531BEC`.

## Team roles

| Role | Members |
|---|---|
| Committers and reviewers | [subhra74](https://github.com/subhra74) |
| Approvers | [subhra74](https://github.com/subhra74) |

- **Committers** may change the source code in this repository without further review.
- **Reviewers** review every change proposed by anyone else (pull requests) before it is merged, paying
  special attention to build scripts and CI configuration (`.github/`, `packaging/`, `pom.xml`).
- **Approvers** approve each signing request by hand before a release is signed.

All team members use multi-factor authentication on GitHub, SignPath and Certum SimplySign.

## Privacy policy

This program will not transfer any information to other networked systems unless specifically requested by
the user or the person installing or operating it. The only connection it makes on its own is a check for
new versions, which sends no user data. See the full [privacy policy](PRIVACY.md).

## Reporting a problem

If you believe a signed XDM file is malicious or was not built from this repository, open an issue at
<https://github.com/subhra74/xdm/issues>. For a file signed by SignPath Foundation you can also report it to SignPath at
support@signpath.io; for a file signed with the Certum certificate, to Certum through <https://www.certum.eu/en/>.
