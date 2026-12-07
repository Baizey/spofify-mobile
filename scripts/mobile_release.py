#!/usr/bin/env python3
"""Build, verify and publish the single APK for the public mobile release channel."""

import argparse
import base64
import binascii
from datetime import datetime
import hashlib
import http.client
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
import time
import urllib.error
import urllib.parse
import urllib.request
import zipfile


REPO = "Baizey/spofify-mobile"
MAIN = "refs/heads/main"
UNSIGNED = "mobile-unsigned.apk"
MANIFEST = "mobile-plan.json"
API = f"https://api.github.com/repos/{REPO}"
UPLOADS = f"https://uploads.github.com/repos/{REPO}"
ASSET = "spofify-mobile-release.apk"
RELEASE_ID = "dev.spofify.mobile.release"
MAX_CODE = 2_100_000_000
MAX_VERSION_COMPONENT = 2**32 - 1
BUMPS = ("major", "minor", "patch")
TITLE_PREFIX = "Spofify Mobile "
MAX_BYTES = 150 * 1024 * 1024
MAX_LATEST_BYTES = 128 * 1024
ASSET_CDN = "release-assets.githubusercontent.com"
ASSET_MAX_REDIRECTS = 3
ASSET_TIMEOUT = 120
CERT_FILE = Path(__file__).with_name("mobile-release-cert.sha256")
WAITS = (0, 2, 4, 8, 16, 30)
SIGN_SECRETS = ("MOBILE_KEYSTORE_B64", "MOBILE_KEYSTORE_PASSWORD", "MOBILE_KEY_ALIAS", "MOBILE_KEY_PASSWORD")
TOKEN_ENV = "GH_TOKEN"


class InvalidRelease(Exception):
    pass


def need(condition, message):
    if not condition:
        raise InvalidRelease(message)


def version_code(text):
    need(isinstance(text, str) and re.fullmatch(r"[1-9][0-9]{0,9}", text),
         "Version code must be a positive decimal integer without leading zeroes.")
    code = int(text)
    need(code <= MAX_CODE, f"Version code must not exceed {MAX_CODE}.")
    return code


def version_name(text):
    need(re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9.+_-]{0,79}", text),
         "Version name must be 1–80 ASCII letters/digits or .+_-, starting with a letter or digit.")
    return text


def stable_version(text):
    need(isinstance(text, str) and re.fullmatch(r"(?:0|[1-9][0-9]{0,9})(?:\.(?:0|[1-9][0-9]{0,9})){2}", text),
         "Expected a stable X.Y.Z version without leading zeroes.")
    parts = tuple(map(int, text.split(".")))
    need(all(part <= MAX_VERSION_COMPONENT for part in parts), "Version component outside supported range.")
    return parts


def tag_code(tag):
    need(isinstance(tag, str) and tag, "GitHub returned a missing tag name.")
    return version_code(tag.removeprefix("mobile-v")) if tag.startswith("mobile-v") else None


def cert_hash(value):
    need(re.fullmatch(r"[0-9a-fA-F]{64}", value),
         "Invalid or unconfigured certificate SHA-256 anchor. See docs/mobile-release.md.")
    return value.lower()


def signing_anchor(path):
    return cert_hash(path.read_text(encoding="ascii").strip())


def build_tool(name):
    sdk = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT")
    need(sdk, "Set ANDROID_HOME to an SDK with Android build-tools 36.0.0.")
    return Path(sdk) / "build-tools" / "36.0.0" / name


def tool(name, *args, sensitive=False):
    env = {key: value for key, value in os.environ.items() if key not in (*SIGN_SECRETS, TOKEN_ENV)}
    if sensitive:
        for key in ("MOBILE_KEYSTORE_PASSWORD", "MOBILE_KEY_PASSWORD"):
            env[key] = os.environ[key]
    result = subprocess.run([build_tool(name), *args], capture_output=True, text=True, check=False,
                            env={**env, "LC_ALL": "C"})
    if result.returncode != 0:
        if not sensitive:
            print(result.stderr.strip(), file=sys.stderr)
        raise InvalidRelease(f"{name} failed; check toolchain or APK/signing inputs.")
    return result.stdout


def require_no_vcs_metadata(apk):
    try:
        with zipfile.ZipFile(apk) as package:
            need("META-INF/version-control-info.textproto" not in package.namelist(),
                 "APK contains build VCS metadata; do not publish it.")
    except zipfile.BadZipFile as exc:
        raise InvalidRelease("APK is not a readable ZIP package.") from exc


def require_apk(apk, app_id, code, name, *, debug=False):
    need(apk.is_file() and 0 < apk.stat().st_size <= MAX_BYTES, "APK missing, empty or over 150 MiB.")
    if not debug:
        require_no_vcs_metadata(apk)
    output = tool("aapt", "dump", "badging", apk)
    packages = [line for line in output.splitlines() if line.startswith("package:")]
    need(len(packages) == 1, "APK tool did not report exactly one package.")
    fields = dict(re.findall(r"\b([A-Za-z][A-Za-z0-9]*)='([^']*)'", packages[0]))
    need(fields.get("name") == app_id, "Unexpected APK application ID.")
    need(fields.get("versionCode") == str(code), "APK versionCode does not match requested code.")
    need(fields.get("versionName") == name, "APK versionName does not match requested name.")
    manifest = tool("aapt", "dump", "xmltree", apk, "AndroidManifest.xml")
    need("versionCodeMajor" not in fields and not re.search(r"^\s*A: android:versionCodeMajor\b", manifest, re.MULTILINE),
         "APK must not set versionCodeMajor.")
    need("split" not in fields and not any(line.startswith("uses-split:") for line in output.splitlines()),
         "Expected a universal APK, not a split APK.")
    need(("application-debuggable" in output.splitlines()) == debug, "Unexpected debuggable flag.")
    need("sdkVersion:'26'" in output.splitlines(), "Unexpected APK minimum Android SDK.")


def verify_apk(apk, code, name, expected_cert):
    require_apk(apk, RELEASE_ID, code, name)
    tool("zipalign", "-c", "-P", "16", "4", apk)
    output = tool("apksigner", "verify", "--verbose", "--print-certs", "-Werr", apk)
    signers = re.findall(r"^Signer #([0-9]+) certificate SHA-256 digest: ([0-9a-fA-F]{64})$",
                         output, re.MULTILINE)
    need(len(signers) == 1 and signers[0][0] == "1" and "Number of signers: 1" in output.splitlines(),
         "APK must have exactly one verified signer.")
    need(cert_hash(signers[0][1]) == expected_cert, "APK signer does not match the public certificate anchor.")


def stage_unsigned(directory, apk, code, name):
    files = list(directory.rglob("*.apk"))
    need(len(files) == 1, "Release build must produce exactly one APK.")
    require_apk(files[0], RELEASE_ID, code, name)
    shutil.copyfile(files[0], apk)


def sign_apk(unsigned, signed, code, name, expected_cert):
    require_apk(unsigned, RELEASE_ID, code, name)
    need(not signed.exists(), "Refusing to overwrite a signed APK.")
    need(all(os.environ.get(key) for key in SIGN_SECRETS), "Mobile signing secrets are missing.")
    with tempfile.TemporaryDirectory(prefix="mobile-sign-") as path:
        directory = Path(path)
        keystore = directory / "release.p12"
        try:
            keystore.write_bytes(base64.b64decode(os.environ["MOBILE_KEYSTORE_B64"], validate=True))
        except (binascii.Error, ValueError) as exc:
            raise InvalidRelease("MOBILE_KEYSTORE_B64 must contain single-line base64.") from exc
        aligned = directory / "aligned.apk"
        output = directory / ASSET
        tool("zipalign", "-P", "16", "-f", "4", unsigned, aligned)
        tool("apksigner", "sign", "--ks", keystore, "--ks-type", "PKCS12",
             "--ks-key-alias", os.environ["MOBILE_KEY_ALIAS"], "--ks-pass", "env:MOBILE_KEYSTORE_PASSWORD",
             "--key-pass", "env:MOBILE_KEY_PASSWORD", "--v4-signing-enabled", "false", "--out", output,
             aligned, sensitive=True)
        verify_apk(output, code, name, expected_cert)
        shutil.copyfile(output, signed)


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


def header_values(headers, name):
    if hasattr(headers, "get_all"):
        return headers.get_all(name, [])
    value = headers.get(name)
    return [] if value is None else [value]


def require_full_response(response):
    encoding = header_values(response.headers, "Content-Encoding")
    need(response.status == 200 and (not encoding or len(encoding) == 1 and encoding[0].lower() == "identity")
         and not header_values(response.headers, "Content-Range"), "Unexpected HTTP status, range or encoding for full body.")
    lengths = header_values(response.headers, "Content-Length")
    if not lengths:
        return None
    need(len(lengths) == 1 and re.fullmatch(r"[0-9]{1,19}", lengths[0]), "Invalid HTTP Content-Length.")
    return int(lengths[0])


def unique_json_object(values):
    mapping = dict(values)
    need(len(mapping) == len(values), "Duplicate JSON key in release data.")
    return mapping


class GitHub:
    def __init__(self, token=None):
        self.token = token
        self.opener = urllib.request.build_opener(urllib.request.ProxyHandler({}), NoRedirect())

    def request(self, path, *, method="GET", payload=None, upload=None, missing=False, paginated=False):
        headers = {"Accept": "application/vnd.github+json", "Accept-Encoding": "identity",
                   "User-Agent": "spofify-mobile-release", "X-GitHub-Api-Version": "2022-11-28"}
        if self.token:
            headers["Authorization"] = f"Bearer {self.token}"
        data = None
        origin = API
        if payload is not None:
            data = json.dumps(payload).encode()
            headers["Content-Type"] = "application/json"
        if upload is not None:
            origin = UPLOADS
            data = upload
            headers.update({"Content-Type": "application/vnd.android.package-archive",
                            "Content-Length": str(os.fstat(upload.fileno()).st_size)})
        request = urllib.request.Request(origin + path, data=data, headers=headers, method=method)
        try:
            latest = path == "/releases/latest"
            with self.opener.open(request, timeout=10 if latest else 60) as response:
                limit = MAX_LATEST_BYTES if latest else 16 * 1024 * 1024
                length = require_full_response(response) if latest else None
                need(length is None or length <= limit, "GitHub API response exceeded size limit.")
                body = response.read(limit + 1)
                need(len(body) <= limit, "GitHub API response exceeded size limit.")
                need(length is None or len(body) == length, "Invalid GitHub API response length.")
                if latest:
                    return json.loads(body.decode("utf-8"), object_pairs_hook=unique_json_object)
                result = json.loads(body)
                if paginated:
                    # Follow the continuation signal, not the header's URL: keep the token on the fixed API route.
                    has_next = any(re.search(r'<[^<>]*>\s*;\s*rel="next"\s*(?:,|$)', link)
                                   for link in header_values(response.headers, "Link"))
                    return result, has_next
                return result
        except urllib.error.HTTPError as exc:
            if missing and exc.code == 404:
                return None
            raise InvalidRelease(f"GitHub API {method} {path} failed (HTTP {exc.code}).") from exc
        except (OSError, ValueError, RecursionError, http.client.HTTPException) as exc:
            raise InvalidRelease(f"GitHub API {method} {path} did not return readable JSON.") from exc

    def all(self, path):
        for page in range(1, 1001):
            items, has_next = self.request(f"{path}?per_page=100&page={page}", paginated=True)
            need(isinstance(items, list) and all(isinstance(item, dict) for item in items),
                 "GitHub API returned invalid list data.")
            yield from items
            if not has_next:
                return
        raise InvalidRelease("GitHub API pagination limit reached; cannot verify complete history.")


def require_public_repo(github):
    repo = github.request("")
    need(repo.get("full_name") == REPO and repo.get("private") is False and repo.get("visibility") == "public",
         f"Expected the canonical {REPO} repository to be public.")


def exact_sha(value):
    need(isinstance(value, str) and re.fullmatch(r"[0-9a-f]{40}", value), "Expected the exact Git commit SHA.")
    return value


def git_commit(ref, name):
    target = ref.get("object", {})
    need(ref.get("ref") == name and target.get("type") == "commit",
         "GitHub did not return the expected public Git commit ref.")
    return exact_sha(target.get("sha"))


def git(*args):
    result = subprocess.run(["git", "--no-replace-objects", *args], check=False, capture_output=True,
                            encoding="utf-8", errors="replace",
                            env={key: value for key, value in os.environ.items() if key != TOKEN_ENV})
    need(result.returncode == 0, f"Git {args[0]} failed: {result.stderr.strip()}")
    return result.stdout


def require_commit(sha):
    need(git("rev-parse", "--verify", exact_sha(sha) + "^{commit}").strip() == sha,
         "Git object is not the expected commit.")


def require_ancestor(base, tip, description):
    try:
        common = git("merge-base", exact_sha(base), exact_sha(tip)).strip()
    except InvalidRelease as exc:
        raise InvalidRelease(f"Cannot establish {description} as an ancestor of the candidate revision.") from exc
    need(common == base, f"{description} is not an ancestor of the candidate revision.")


def require_main(auth, commit):
    need(git_commit(auth.request("/git/ref/heads/main"), MAIN) == commit,
         "Stale release plan: the candidate is no longer canonical main.")


def tag_commit(auth, code):
    ref = f"refs/tags/mobile-v{code}"
    tag = auth.request(f"/git/ref/tags/mobile-v{code}")
    need(tag.get("ref") == ref, "Stable release tag ref does not match the baseline.")
    target = tag.get("object", {})
    for _ in range(10):
        sha = exact_sha(target.get("sha"))
        if target.get("type") == "commit":
            require_commit(sha)
            return sha
        need(target.get("type") == "tag", "Stable release tag does not resolve to a commit.")
        annotated = auth.request(f"/git/tags/{sha}")
        need(annotated.get("sha") == sha, "Stable annotated tag did not match the requested tag object.")
        target = annotated.get("object", {})
    raise InvalidRelease("Stable release tag exceeded the annotated tag lookup limit.")


def github_time(value):
    need(isinstance(value, str) and re.fullmatch(r"[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}Z", value),
         "Missing or invalid GitHub timestamp.")
    datetime.strptime(value, "%Y-%m-%dT%H:%M:%SZ")
    return value


def merged_main_pr(auth, commit):
    for delay in (0, 2, 4, 8):
        time.sleep(delay)
        candidates = [pr for pr in auth.all(f"/commits/{exact_sha(commit)}/pulls")
                      if pr.get("merge_commit_sha") == commit and pr.get("merged_at") is not None
                      and pr.get("base", {}).get("ref") == "main"
                      and pr["base"].get("repo", {}).get("full_name") == REPO]
        if candidates:
            need(len(candidates) == 1, "Ambiguous merged PR association for the candidate commit.")
            return candidates[0]
    return None


def aggregate_bump(commit, baseline):
    range_ = f"{baseline}..{commit}" if baseline else commit
    trailers = git("-c", "trailer.Release-Bump.key=Release-Bump", "log", "-z",
                   "--format=%(trailers:key=Release-Bump,unfold)", range_, "--")
    strongest = "patch"
    for record in trailers.split("\0"):
        for line in record.splitlines():
            match = re.fullmatch(r"(?i:release-bump):[ \t]*(major|minor|patch)", line)
            need(match, "Invalid Release-Bump trailer: expected exactly major, minor or patch.")
            strongest = min(strongest, match[1], key=BUMPS.index)
    return strongest


def stable_release_version(release, code):
    title = release.get("name")
    try:
        need(isinstance(title, str) and title.startswith(TITLE_PREFIX), "Expected a canonical title.")
        return stable_version(title.removeprefix(TITLE_PREFIX))
    except InvalidRelease as exc:
        raise InvalidRelease(f"Stable mobile-v{code} must have the exact title '{TITLE_PREFIX}X.Y.Z': {exc}") from exc


def release_history(auth, *, own_draft=None, own_tag=None):
    highest = 0
    for tag in auth.all("/tags"):
        name = tag.get("name")
        code = tag_code(name)
        if name != own_tag:
            highest = max(highest, code or 0)

    stable = set()
    found_own_draft = False
    for release in auth.all("/releases"):
        code = tag_code(release.get("tag_name"))
        if own_draft is not None and release.get("id") == own_draft[0]:
            need(not found_own_draft and code == own_draft[1] and release.get("name") == own_draft[2]
                 and release.get("draft") is True and release.get("prerelease") is False,
                 "The reserved draft changed during publication.")
            found_own_draft = True
            continue
        if code is None:
            continue
        highest = max(highest, code)
        draft, prerelease = release.get("draft"), release.get("prerelease")
        need(type(draft) is bool and type(prerelease) is bool, f"Missing release status for mobile-v{code}.")
        if not draft and not prerelease:
            stable.add(stable_record(release, code))
    need(own_draft is None or found_own_draft, "The reserved draft is missing from authenticated history.")

    # Latest is a consistency check, not a substitute for the full history.
    latest = auth.request("/releases/latest", missing=True)
    if latest is not None:
        code = tag_code(latest.get("tag_name"))
        if code is not None:
            need(latest.get("draft") is False and latest.get("prerelease") is False
                 and stable_record(latest, code) in stable,
                 "Latest release disagrees with authenticated Mobile release history.")
    return highest, stable


def stable_record(release, code):
    return release_id(release), code, stable_release_version(release, code), github_time(release.get("published_at"))


def resolve_plan(auth, commit, *, own_draft=None, own_tag=None):
    require_commit(commit)
    need(git("rev-parse", "--is-shallow-repository").strip() == "false", "Release planning requires full Git history.")
    highest, stable = release_history(auth, own_draft=own_draft, own_tag=own_tag)
    baseline = None
    previous = (0, 0, 0)
    if stable:
        # Publication time defines the stable baseline; use the monotonically allocated code to break time ties.
        identifier, code, previous, _ = max(stable, key=lambda record: (record[3], record[1]))
        need(sum(record[1] == code for record in stable) == 1, "Ambiguous stable release for the baseline tag.")
        sha = tag_commit(auth, code)
        if sha == commit:
            return None
        require_ancestor(sha, commit, "Stable release tag")
        baseline = {"id": identifier, "code": code, "name": ".".join(map(str, previous)), "commit": sha}
    bump = aggregate_bump(commit, baseline["commit"] if baseline else None)
    need(highest < MAX_CODE, f"No Android version codes remain above {highest}.")
    i = BUMPS.index(bump)
    bumped = previous[:i] + (previous[i] + 1,) + (0,) * (2 - i)
    need(bumped[i] <= MAX_VERSION_COMPONENT, "Version component outside supported range; choose a larger bump.")
    need(all(record[2] < bumped for record in stable), "New version would not be ahead of all stable Mobile releases.")
    return {"commit": commit, "baseline": baseline, "bump": bump, "code": highest + 1, "name": ".".join(map(str, bumped))}


def check_plan(auth, plan, *, draft_id=None, tagged=False):
    commit, code, name = (plan[key] for key in ("commit", "code", "name"))
    if not tagged:
        require_main(auth, commit)
    own_draft = None if draft_id is None else (draft_id, code, TITLE_PREFIX + name)
    own_tag = None
    if tagged:
        # Only exclude the exact tag this attempt created, after checking that it still targets the build.
        own_tag = f"mobile-v{code}"
        need(git_commit(auth.request(f"/git/ref/tags/{own_tag}"), f"refs/tags/{own_tag}") == commit,
             "Reserved tag no longer points to the packaged commit.")
    planned = resolve_plan(auth, commit, own_draft=own_draft, own_tag=own_tag)
    need(planned == plan, f"Packaged plan no longer matches the canonical release plan: {planned}.")


def check_build(auth, artifact, upstream_sha, publisher_sha):
    require_public_repo(auth)
    need(git("rev-parse", "HEAD").strip() == exact_sha(publisher_sha),
         "Publisher checkout does not match the canonical publisher snapshot.")
    require_ancestor(upstream_sha, publisher_sha, "Trusted upstream SHA in the publisher snapshot")
    plan = read_build(artifact)
    commit = plan["commit"]
    require_ancestor(upstream_sha, commit, "Trusted upstream SHA in the packaged candidate")
    require_main(auth, commit)
    need(merged_main_pr(auth, commit) is not None, "Packaged commit is not the result of a merged main PR.")
    check_plan(auth, plan)
    require_apk(artifact / UNSIGNED, RELEASE_ID, plan["code"], plan["name"])
    return plan


def validate_plan(plan):
    need(isinstance(plan, dict) and set(plan) == {"commit", "baseline", "bump", "code", "name"},
         "Invalid release plan fields.")
    exact_sha(plan["commit"])
    need(plan["bump"] in BUMPS, "Invalid release plan bump.")
    for version in (plan, plan["baseline"]) if plan["baseline"] is not None else (plan,):
        if version is not plan:
            need(isinstance(version, dict) and set(version) == {"id", "code", "name", "commit"},
                 "Invalid release baseline fields.")
            exact_sha(version["commit"])
            release_id(version)
        need(type(version["code"]) is int and 0 < version["code"] <= MAX_CODE, "Invalid manifest version code.")
        stable_version(version["name"])
    return plan


def apk_digest(path):
    need(path.is_file() and not path.is_symlink() and 0 < path.stat().st_size <= MAX_BYTES,
         "Missing, unsafe, empty or oversized APK.")
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def stage_build(plan, directory, artifact):
    need(git("rev-parse", "HEAD").strip() == plan["commit"], "Package checkout does not match the planned SHA.")
    artifact.mkdir()
    apk = artifact / UNSIGNED
    stage_unsigned(directory, apk, plan["code"], plan["name"])
    (artifact / MANIFEST).write_text(json.dumps({"plan": plan, "sha256": apk_digest(apk)}), encoding="utf-8")


def read_build(artifact):
    need({p.name for p in artifact.iterdir()} == {MANIFEST, UNSIGNED}, "Unexpected release artifact files.")
    manifest = artifact / MANIFEST
    need(manifest.is_file() and not manifest.is_symlink() and manifest.stat().st_size <= 4096,
         "Missing, unsafe or oversized release manifest.")
    data = json.loads(manifest.read_text(encoding="utf-8"), object_pairs_hook=unique_json_object)
    need(isinstance(data, dict) and set(data) == {"plan", "sha256"}, "Invalid release manifest fields.")
    digest = data["sha256"]
    need(isinstance(digest, str) and re.fullmatch(r"[0-9a-f]{64}", digest)
         and digest == apk_digest(artifact / UNSIGNED), "Unsigned APK does not match the release artifact digest.")
    return validate_plan(data["plan"])


def browser_url(tag):
    return f"https://github.com/{REPO}/releases/download/{tag}/{ASSET}"


def approved_asset_redirect(location):
    need(location and len(location) <= 8192 and not re.search(r"[^\x21-\x7e]|[\\#]", location),
         "Unsafe APK download redirect.")
    parsed = urllib.parse.urlsplit(location)
    need(parsed.scheme == "https" and parsed.netloc == ASSET_CDN and parsed.path.startswith("/"),
         "APK download redirected outside the approved GitHub CDN.")
    return location


def verify_public_download(tag, size, digest):
    """Fetch the same canonical APK bytes as the updater; never use API auth or redirects implicitly."""
    need(tag_code(tag) is not None and 0 < size <= MAX_BYTES, "Invalid public APK tag or size.")
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}), NoRedirect())
    url = browser_url(tag)
    deadline = time.monotonic() + ASSET_TIMEOUT
    for hop in range(ASSET_MAX_REDIRECTS + 1):
        need(time.monotonic() < deadline, "Public APK download exceeded time limit.")
        request = urllib.request.Request(url, headers={"Accept-Encoding": "identity", "Accept": "application/octet-stream",
                                                       "User-Agent": "Spofify-Mobile-Updater"})
        try:
            with opener.open(request, timeout=min(10, max(0.1, deadline - time.monotonic()))) as response:
                length = require_full_response(response)
                need(length is None or length == size, "Public APK Content-Length does not match signed APK.")
                downloaded = 0
                actual = hashlib.sha256()
                while True:
                    need(time.monotonic() < deadline, "Public APK download exceeded time limit.")
                    chunk = response.read1(min(64 * 1024, size - downloaded + 1))
                    need(time.monotonic() < deadline, "Public APK download exceeded time limit.")
                    if not chunk:
                        break
                    downloaded += len(chunk)
                    need(downloaded <= size, "Public APK exceeds the signed APK size.")
                    actual.update(chunk)
                need(downloaded == size, "Public APK size does not match signed APK.")
                need("sha256:" + actual.hexdigest() == digest, "Public APK SHA-256 does not match signed APK.")
                return
        except urllib.error.HTTPError as exc:
            with exc:
                if exc.code not in (301, 302, 303, 307, 308):
                    raise InvalidRelease(f"Anonymous APK download failed (HTTP {exc.code}).") from exc
                need(hop < ASSET_MAX_REDIRECTS, "Public APK exceeded redirect limit.")
                urls = exc.headers.get_all("Location", [])
                need(len(urls) == 1, "Missing or ambiguous APK download redirect.")
                try:
                    url = approved_asset_redirect(urls[0])
                except ValueError as invalid:
                    raise InvalidRelease("Invalid APK download redirect.") from invalid
        except (OSError, http.client.HTTPException, ValueError) as exc:
            raise InvalidRelease("Anonymous APK download did not return readable bytes.") from exc


def release_id(release):
    identifier = release.get("id")
    need(type(identifier) is int and identifier > 0, "GitHub did not return a valid release ID.")
    return identifier


def require_shape(release, identifier, tag, title, size, digest, *, draft, pending_digest=False):
    need(release_id(release) == identifier and release.get("tag_name") == tag
         and release.get("draft") is draft and release.get("prerelease") is False,
         "Release is not the expected stable draft/public release.")
    need(release.get("name") == title, "Release title does not match the packaged versionName.")
    assets = release.get("assets")
    need(isinstance(assets, list), "Missing release assets list.")
    if pending_digest and not assets:
        return False
    need(len(assets) == 1 and isinstance(assets[0], dict), "Release must have exactly one asset.")
    asset = assets[0]
    need(asset.get("name") == ASSET and asset.get("state") == "uploaded",
         "Unexpected release asset name or upload state.")
    # Drafts may use GitHub's temporary "untagged-..." download URL; only the public URL is a contract.
    if not draft:
        need(asset.get("browser_download_url") == browser_url(tag), "Unexpected public APK download URL.")
    need(type(asset.get("size")) is int and 0 < asset["size"] <= MAX_BYTES and asset["size"] == size,
         "GitHub asset size does not match the signed APK (or is over 150 MiB).")
    value = asset.get("digest")
    if pending_digest and value in (None, ""):
        return False
    need(isinstance(value, str) and re.fullmatch(r"sha256:[0-9a-fA-F]{64}", value)
         and value.lower() == digest, "GitHub asset SHA-256 digest is missing or mismatched.")
    return True


def publish(auth, apk, plan):
    commit, code, name = (plan[key] for key in ("commit", "code", "name"))
    exact_sha(commit)
    tag = f"mobile-v{code}"
    title = TITLE_PREFIX + name
    need(apk.name == ASSET, f"Expected the signed APK to be named {ASSET}.")
    verify_apk(apk, code, name, signing_anchor(CERT_FILE))
    digest = "sha256:" + apk_digest(apk)
    size = apk.stat().st_size

    require_public_repo(auth)
    check_plan(auth, plan)
    require_main(auth, commit)
    draft = auth.request("/releases", method="POST", payload={
        "tag_name": tag, "name": title, "target_commitish": commit, "body": "", "draft": True,
        "prerelease": False, "generate_release_notes": False, "make_latest": "false",
    })
    identifier = release_id(draft)
    path = f"/releases/{identifier}"
    need(draft.get("tag_name") == tag and draft.get("name") == title and draft.get("target_commitish") == commit
         and draft.get("draft") is True and draft.get("prerelease") is False and draft.get("assets") == [],
         "GitHub did not reserve the expected empty draft targeting the packaged commit.")
    with apk.open("rb") as stream:
        require_main(auth, commit)
        auth.request(f"{path}/assets?name={ASSET}", method="POST", upload=stream)
    for delay in WAITS:
        time.sleep(delay)
        draft = auth.request(path)
        need(draft.get("target_commitish") == commit, "Draft no longer targets the packaged commit.")
        if require_shape(draft, identifier, tag, title, size, digest, draft=True, pending_digest=True):
            break
    else:
        raise InvalidRelease("GitHub did not supply the APK digest before timeout; release remains a draft.")

    check_plan(auth, plan, draft_id=identifier)
    # Create-only, as on Desktop. Never reuse an existing tag, even if it has the same SHA.
    ref = f"refs/tags/{tag}"
    require_main(auth, commit)
    created = auth.request("/git/refs", method="POST", payload={"ref": ref, "sha": commit})
    need(git_commit(created, ref) == commit, "Release tag does not match the packaged commit.")
    check_plan(auth, plan, draft_id=identifier, tagged=True)
    draft = auth.request(path)
    need(draft.get("target_commitish") == commit, "Draft no longer targets the packaged commit.")
    require_shape(draft, identifier, tag, title, size, digest, draft=True)
    # The immutable tag is the commit point. Finish this release under the history lock even if main advances.
    try:
        auth.request(path, method="PATCH", payload={"draft": False, "prerelease": False, "make_latest": "true"})
        last_error = None
        for delay in WAITS:
            time.sleep(delay)
            try:
                latest = auth.request("/releases/latest")
                require_shape(latest, identifier, tag, title, size, digest, draft=False)
                need(git_commit(auth.request(f"/git/ref/tags/{tag}"), ref) == commit,
                     "Published tag does not point to the packaged commit.")
                _, stable = release_history(auth)
                current = stable_record(latest, code)
                need(current in stable and all(record == current or (record[1] < code and record[2] < current[2]
                                                                     and record[3] <= current[3]) for record in stable),
                     "Published release is not ahead of all other stable Mobile releases; inspect for a race.")
                verify_public_download(tag, size, digest)
                print(f"Verified latest release and public APK: {tag}, {ASSET}, {size} bytes, {digest}")
                return
            except InvalidRelease as exc:
                last_error = exc
        raise InvalidRelease(f"Final release verification did not complete: {last_error}")
    except InvalidRelease as exc:
        raise InvalidRelease(f"Release may already be public; inspect {tag} before taking action. {exc}") from exc


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest="command", required=True)
    debug = sub.add_parser("verify-debug")
    debug.add_argument("apk", type=Path)
    sub.add_parser("plan")
    stage = sub.add_parser("stage-build")
    stage.add_argument("--plan", required=True)
    stage.add_argument("directory", type=Path)
    stage.add_argument("artifact", type=Path)
    check = sub.add_parser("check-plan")
    check.add_argument("--upstream-sha", required=True)
    check.add_argument("--publisher-sha", required=True)
    check.add_argument("artifact", type=Path)
    publication = sub.add_parser("publish")
    publication.add_argument("artifact", type=Path)
    publication.add_argument("apk", type=Path)
    for command in ("stage-unsigned", "sign", "verify-apk"):
        options = sub.add_parser(command)
        options.add_argument("--version-code", required=True)
        options.add_argument("--version-name", required=True)
        if command == "stage-unsigned":
            options.add_argument("directory", type=Path)
        options.add_argument("apk", type=Path)
        if command in ("sign", "verify-apk"):
            options.add_argument("--cert-file", type=Path, default=CERT_FILE,
                                 help="Override for disposable-key tests only")
        if command == "sign":
            options.add_argument("--unsigned", type=Path, required=True)
    args = parser.parse_args()
    try:
        if args.command == "verify-debug":
            require_apk(args.apk, "dev.spofify.mobile", 1, "0.1.0", debug=True)
            tool("apksigner", "verify", args.apk)
        elif args.command == "stage-build":
            stage_build(validate_plan(json.loads(args.plan, object_pairs_hook=unique_json_object)),
                        args.directory, args.artifact)
        elif args.command in ("plan", "check-plan", "publish"):
            token = os.environ.get(TOKEN_ENV)
            need(token, "Missing GitHub Actions token (GH_TOKEN).")
            auth = GitHub(token)
            if args.command == "plan":
                require_public_repo(auth)
                commit = exact_sha(git("rev-parse", "HEAD").strip())
                require_main(auth, commit)
                pr = merged_main_pr(auth, commit)
                if pr is None:
                    print("Canonical main tip is not the result of a merged main PR; no release.", file=sys.stderr)
                    return
                require_main(auth, commit)
                plan = resolve_plan(auth, commit)
                if plan is None:
                    print("Canonical main tip is already published; no release.", file=sys.stderr)
                    return
                signing_anchor(CERT_FILE)
                require_main(auth, commit)
                print(f"commit={commit}\nversion_code={plan['code']}\nversion_name={plan['name']}")
                print("plan=" + json.dumps(plan, separators=(",", ":")))
            elif args.command == "check-plan":
                plan = check_build(auth, args.artifact, args.upstream_sha, args.publisher_sha)
                print(f"version_code={plan['code']}\nversion_name={plan['name']}")
            else:
                publish(auth, args.apk, read_build(args.artifact))
        else:
            code, name = version_code(args.version_code), version_name(args.version_name)
            if args.command == "stage-unsigned":
                stage_unsigned(args.directory, args.apk, code, name)
            else:
                expected = signing_anchor(args.cert_file)
                if args.command == "sign":
                    sign_apk(args.unsigned, args.apk, code, name, expected)
                elif args.command == "verify-apk":
                    verify_apk(args.apk, code, name, expected)
    except (InvalidRelease, OSError, ValueError, AttributeError, TypeError, RecursionError) as exc:
        parser.exit(1, f"Mobile release: {exc}\n")


if __name__ == "__main__":
    main()
