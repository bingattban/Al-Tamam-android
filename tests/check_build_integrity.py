"""Offline build inputs and packaged local-app permission checks.

Wrapper hashes are published at https://gradle.org/release-checksums/.
The older official wrapper is retained for the previously tested phone toolchain.
This is not a complete verification of resolved dependency artifacts or CVEs.
"""
import hashlib
from pathlib import Path
import re
import sys

ROOT = Path(__file__).resolve().parents[1]
WRAPPER_SHA256 = '2db75c40782f5e8ba1fc278a5574bab070adccb2d21ca5a6e5ed840888448046'
EXPECTED_PROPERTIES = r'''distributionBase=GRADLE_USER_HOME
distributionPath=wrapper/dists
distributionUrl=https\://services.gradle.org/distributions/gradle-9.6.1-bin.zip
distributionSha256Sum=9c0f7faeeb306cb14e4279a3e084ca6b596894089a0638e68a07c945a32c9e14
networkTimeout=10000
zipStoreBase=GRADLE_USER_HOME
zipStorePath=wrapper/dists
'''


def verify_wrapper(root):
    wrapper = root / 'gradle/wrapper'
    jar = wrapper / 'gradle-wrapper.jar'
    props = wrapper / 'gradle-wrapper.properties'
    for path in (root / 'gradle', wrapper, jar, props):
        if path.is_symlink():
            return False
    try:
        # Compare the entire properties file: reject duplicate or escaped keys,
        # unapproved storage paths, extra properties and alternate URLs.
        return (jar.is_file() and props.is_file()
                and jar.stat().st_size == 43583
                and hashlib.sha256(jar.read_bytes()).hexdigest() == WRAPPER_SHA256
                and props.read_text(encoding='ascii') == EXPECTED_PROPERTIES)
    except (OSError, UnicodeError):
        return False


def local_apk_permissions(report, *, test_apk=False):
    # aapt dump permissions lists the merged manifest, including dependencies.
    # Require expected package and known permission so empty output cannot pass.
    lines = [line.strip() for line in report.splitlines() if line.strip()]
    packages = [line for line in lines if line.startswith('package:')]
    expected = 'package: com.altamam.app.acceptance' + ('.test' if test_apk else '')
    if packages != [expected]:
        return False
    requested = []
    for line in lines:
        if line.startswith('uses-permission'):
            match = re.fullmatch(r"uses-permission(?:-sdk-\d+)?: name='([^']+)'(?:\s+.*)?", line)
            if not match:
                return False
            requested.append(match.group(1))
    return ('android.permission.INTERNET' not in requested
            and (test_apk or 'android.permission.RECEIVE_BOOT_COMPLETED' in requested))


def main():
    try:
        if sys.argv[1:] == ['wrapper']:
            ok = verify_wrapper(ROOT)
        elif len(sys.argv) == 3 and sys.argv[1] in ('local-apk', 'local-test-apk'):
            ok = local_apk_permissions(Path(sys.argv[2]).read_text(encoding='utf-8'),
                                       test_apk=sys.argv[1] == 'local-test-apk')
        else:
            return 2
    except (OSError, UnicodeError):
        ok = False
    print(('PASS' if ok else 'FAIL') + ': build integrity ' + sys.argv[1])
    return 0 if ok else 1


if __name__ == '__main__':
    sys.exit(main())
