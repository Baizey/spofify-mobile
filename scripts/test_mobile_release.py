import contextlib
import copy
from email.message import Message
import hashlib
import io
import json
from pathlib import Path
import re
import subprocess
import tempfile
import unittest
from unittest.mock import MagicMock, Mock, patch
from urllib.error import HTTPError
import zipfile

import mobile_release as release


class VersionTest(unittest.TestCase):
    def test_codes(self):
        for bad in ("", "0", "01", "+1", "-1", "1.0", " 1", "1\n", "١", "2100000001", "9" * 5000):
            with self.subTest(bad=bad[:16]), self.assertRaises(release.InvalidRelease):
                release.version_code(bad)
        self.assertEqual(release.version_code("1"), 1)
        self.assertEqual(release.version_code("2100000000"), 2100000000)

    def test_names(self):
        self.assertEqual(release.version_name("1.2.3-rc_0+4"), "1.2.3-rc_0+4")
        for bad in ("", "-1", "1\n2", "1 2", "1/2", "1'2", "1;true", "1" * 81):
            with self.subTest(bad=bad), self.assertRaises(release.InvalidRelease):
                release.version_name(bad)

    def test_unconfigured_or_invalid_certificate_fails_closed(self):
        for bad in ("UNCONFIGURED", "", "abc", "F" * 63, "g" * 64):
            with self.subTest(bad=bad), self.assertRaises(release.InvalidRelease):
                release.cert_hash(bad)
        self.assertEqual(release.cert_hash("AB" * 32), "ab" * 32)


class WorkflowGuardTest(unittest.TestCase):
    def test_reruns_cannot_reuse_successful_job_outputs(self):
        workflows = Path(__file__).resolve().parents[1] / ".github/workflows"
        for file, jobs in (("mobile-release.yml", ("plan", "package")), ("mobile-publish.yml", ("upstream", "publish"))):
            lines = (workflows / file).read_text().splitlines()
            for job in jobs:
                with self.subTest(file=file, job=job):
                    body = []
                    for line in lines[lines.index(f"  {job}:") + 1:]:
                        if re.match(r"^  \S", line):
                            break
                        body.append(line)
                    clause = next((i for i, line in enumerate(body) if line.startswith("    if: ")), None)
                    self.assertIsNotNone(clause, "A workflow-level or upstream guard does not cover failed-job reruns.")
                    condition = body[clause].removeprefix("    if: ")
                    if condition == ">-":
                        condition = ""
                        for line in body[clause + 1:]:
                            if not line.startswith("      "):
                                break
                            condition += " " + line.strip()
                    self.assertIn("github.run_attempt == '1'", condition)
                    # No disjunction may bypass the guard (only the final allowed source-event pair).
                    condition = condition.replace(
                        "(github.event.workflow_run.event == 'push' || github.event.workflow_run.event == 'workflow_dispatch')", ""
                    )
                    self.assertNotIn("||", condition)


def mobile_release(code, name, *, draft=False, prerelease=False, published="2026-01-01T00:00:00Z"):
    return {"id": code, "tag_name": f"mobile-v{code}", "name": name, "draft": draft, "prerelease": prerelease,
            "published_at": None if draft else published}


def commit_ref(ref, sha):
    return {"ref": ref, "object": {"type": "commit", "sha": sha}}


class GitTestCase(unittest.TestCase):
    def setUp(self):
        tmp = self.enterContext(tempfile.TemporaryDirectory())
        self.enterContext(contextlib.chdir(tmp))
        self.local_git("init", "--quiet", "-b", "main")
        self.local_git("config", "user.name", "Fixture")
        self.local_git("config", "user.email", "fixture@example.invalid")
        self.local_git("config", "commit.gpgsign", "false")
        self.base = self.commit("Baseline")

    def local_git(self, *args):
        return subprocess.check_output(["git", *args], text=True).strip()

    def commit(self, message):
        self.local_git("commit", "--quiet", "--allow-empty", "-m", message)
        return self.local_git("rev-parse", "HEAD")


class PlanTest(GitTestCase):
    def history(self, tags=(), releases=(), latest=None, *, refs=None, pulls=None):
        auth = Mock()
        lists = {"/tags": [{"name": tag} for tag in tags], "/releases": releases, **(pulls or {})}
        auth.all.side_effect = lists.__getitem__
        replies = {"": {"full_name": release.REPO, "private": False, "visibility": "public"},
                   "/releases/latest": latest, "/git/ref/heads/main": commit_ref(release.MAIN, self.local_git("rev-parse", "HEAD"))}
        for code, sha in (refs or {}).items():
            ref = f"refs/tags/mobile-v{code}"
            replies[f"/git/ref/tags/mobile-v{code}"] = commit_ref(ref, sha)

        def request(path, **_):
            if path not in replies:
                raise release.InvalidRelease(f"Missing ref: {path}")
            return replies[path]

        auth.request.side_effect = request
        return auth

    def test_first_release_and_ignored_broker(self):
        broker = {"tag_name": "ci-broker-b6eb54f", "draft": False, "prerelease": False, "assets": []}
        for auth in (self.history(), self.history((broker["tag_name"],), [broker], broker)):
            for bump, name in (("major", "1.0.0"), ("minor", "0.1.0"), ("patch", "0.0.1")):
                self.local_git("reset", "--hard", self.base)
                candidate = self.commit(f"First release\n\nRelease-Bump: {bump}")
                with self.subTest(bump=bump):
                    plan = release.resolve_plan(auth, candidate)
                    self.assertEqual((plan["code"], plan["name"], plan["baseline"]), (1, name, None))

    def test_strongest_across_squashes_and_normal_merges_then_later_patch(self):
        released = mobile_release(4, "Spofify Mobile 2.0.2")
        self.commit("Squashed first PR\n\nRelease-Bump: minor")
        self.commit("Squashed second PR\n\nRelease-Bump: minor")
        self.local_git("checkout", "-qb", "feature")
        self.commit("Breaking changes\n\nrElEaSe-BuMp: major")
        self.local_git("checkout", "-q", "main")
        self.local_git("merge", "--quiet", "--no-ff", "feature", "-m", "Merge PR")
        candidate = self.commit("Docs\n\nRelease-Bump: patch")
        plan = release.resolve_plan(self.history(releases=[released], refs={4: self.base}), candidate)
        self.assertEqual((plan["bump"], plan["code"], plan["name"]), ("major", 5, "3.0.0"))
        shipped = mobile_release(5, "Spofify Mobile 3.0.0", published="2026-01-02T00:00:00Z")
        next_tip = self.commit("Unmarked patch")
        auth = self.history(releases=[shipped, released], refs={4: self.base, 5: candidate})
        plan = release.resolve_plan(auth, next_tip)
        self.assertEqual((plan["bump"], plan["code"], plan["name"]), ("patch", 6, "3.0.1"))
        self.assertIsNone(release.resolve_plan(auth, candidate))

    def test_uses_last_published_and_separate_code_maximum(self):
        older = mobile_release(10, "Spofify Mobile 2.9.49")
        last = mobile_release(17, "Spofify Mobile 2.10.3", published="2026-01-02T00:00:00Z")
        draft = mobile_release(30, "Spofify Mobile 10.0.0", draft=True)
        prerelease = mobile_release(40, "legacy prerelease title", prerelease=True)
        tip = self.commit("Patch")
        for stable_releases in ([older, last], [last, older]):
            for tags, extras, expected_code in (
                ((), [], 18), ((), [draft], 31), ((), [draft, prerelease], 41),
                (("mobile-v50",), [draft, prerelease], 51),
            ):
                auth = self.history(tags, stable_releases + extras, older, refs={17: self.base})
                plan = release.resolve_plan(auth, tip)
                self.assertEqual((plan["code"], plan["name"]), (expected_code, "2.10.4"))

    def test_missing_unknown_and_nonancestor_baseline_tags(self):
        released = mobile_release(4, "Spofify Mobile 2.0.2")
        future = self.commit("Not in candidate history")
        for refs, reason in (({}, "Missing ref"), ({4: "a" * 40}, "rev-parse failed"), ({4: future}, "not an ancestor")):
            with self.subTest(refs=refs), self.assertRaisesRegex(release.InvalidRelease, reason):
                release.resolve_plan(self.history(releases=[released], refs=refs), self.base)

    def test_invalid_trailers_fail_even_with_valid_major(self):
        for bad in ("MAJOR", "medium", "", "minor extra", "patch\n continued"):
            self.local_git("reset", "--hard", self.base)
            self.commit("Breaking\n\nRelease-Bump: major")
            candidate = self.commit(f"Invalid\n\nrElease-Bump: {bad}")
            with self.subTest(bad=bad), self.assertRaisesRegex(release.InvalidRelease, "Invalid Release-Bump"):
                release.resolve_plan(self.history(), candidate)

    def test_malformed_reserved_metadata_does_not_get_bypassed(self):
        for tag in ("mobile-v0004", "mobile-v", "mobile-v4-rc1", "mobile-v2100000001"):
            with self.subTest(tag=tag), self.assertRaisesRegex(release.InvalidRelease, "Version code"):
                release.resolve_plan(self.history((tag,)), self.base)
        for title in (None, "mobile-v4", "Spofify Mobile 01.2.3", "Spofify Mobile 1.2.3-alpha",
                      "Spofify Mobile 1.2.3 ", "Spofify Mobile 1.2.3\n", "Spofify Mobile 4294967296.0.0"):
            with self.subTest(title=title), self.assertRaisesRegex(release.InvalidRelease, "exact title"):
                release.resolve_plan(self.history(releases=[mobile_release(4, title)]), self.base)
        invalid = mobile_release(4, "Spofify Mobile 1.2.3")
        invalid.pop("draft")
        with self.assertRaisesRegex(release.InvalidRelease, "Missing release status"):
            release.resolve_plan(self.history(releases=[invalid]), self.base)

    def test_fails_closed_if_latest_disagrees(self):
        record = mobile_release(4, "Spofify Mobile 1.2.3")
        for auth in (self.history(latest=record),
                     self.history(releases=[dict(record, name="Spofify Mobile 1.2.4")], latest=record)):
            with self.assertRaisesRegex(release.InvalidRelease, "Latest release disagrees"):
                release.resolve_plan(auth, self.base)

    def test_version_limits(self):
        with self.assertRaisesRegex(release.InvalidRelease, "No Android version codes remain"):
            release.resolve_plan(self.history((f"mobile-v{release.MAX_CODE}",)), self.base)
        auth = self.history(releases=[mobile_release(5, "Spofify Mobile 0.0.4294967295")], refs={5: self.base})
        with self.assertRaisesRegex(release.InvalidRelease, "outside supported range"):
            release.resolve_plan(auth, self.commit("Patch"))
        plan = release.resolve_plan(auth, self.commit("Minor\n\nRelease-Bump: minor"))
        self.assertEqual((plan["code"], plan["name"]), (6, "0.1.0"))

    def test_requires_all_planned_fields_and_rejects_already_published_plan(self):
        tip = self.commit("Patch")
        auth = self.history()
        plan = release.resolve_plan(auth, tip)
        for change in ({"code": 2}, {"name": "0.1.0"}, {"bump": "minor"}):
            with self.subTest(change=change), self.assertRaisesRegex(release.InvalidRelease, "no longer matches"):
                release.check_plan(auth, dict(plan, **change))
        release.check_plan(auth, plan)
        published = mobile_release(1, "Spofify Mobile 0.0.1")
        with self.assertRaisesRegex(release.InvalidRelease, "no longer matches.*None"):
            release.check_plan(self.history(releases=[published], refs={1: tip}), plan)

    def test_resolution_uses_tags_and_releases_beyond_first_page(self):
        tip = self.commit("Patch")
        github = release.GitHub("fixture-token")
        github.request = Mock(side_effect=[
            ([{"name": "unrelated"}] * 100, True), ([{"name": "mobile-v101"}], False),
            ([{"tag_name": "unrelated"}] * 100, True), ([mobile_release(7, "Spofify Mobile 1.10.0")], False),
            None, commit_ref("refs/tags/mobile-v7", self.base),
        ])
        plan = release.resolve_plan(github, tip)
        self.assertEqual((plan["code"], plan["name"]), (102, "1.10.1"))
        self.assertEqual([c.args[0] for c in github.request.call_args_list], [
            "/tags?per_page=100&page=1", "/tags?per_page=100&page=2",
            "/releases?per_page=100&page=1", "/releases?per_page=100&page=2", "/releases/latest", "/git/ref/tags/mobile-v7",
        ])

    def test_merged_pr_association_requires_exact_candidate_and_canonical_main(self):
        pr = {"merge_commit_sha": self.base, "merged_at": "2026-01-01T00:00:00Z",
              "base": {"ref": "main", "repo": {"full_name": release.REPO}}}
        auth = Mock()
        auth.all.side_effect = [[], [pr]]
        with patch.object(release.time, "sleep"):
            self.assertEqual(release.merged_main_pr(auth, self.base), pr)
            for wrong in (dict(pr, merge_commit_sha="a" * 40), dict(pr, merged_at=None),
                          dict(pr, base={"ref": "elsewhere", "repo": {"full_name": release.REPO}}),
                          dict(pr, base={"ref": "main", "repo": {"full_name": "fork/example"}})):
                auth.all.side_effect = None
                auth.all.return_value = [wrong]
                self.assertIsNone(release.merged_main_pr(auth, self.base))
            auth.all.side_effect = release.InvalidRelease("API failed")
            with self.assertRaisesRegex(release.InvalidRelease, "API failed"):
                release.merged_main_pr(auth, self.base)
        auth.all.assert_called_with(f"/commits/{self.base}/pulls")

    def test_publisher_trusts_its_snapshot_and_independently_checks_candidate(self):
        self.local_git("checkout", "-qb", "other")
        unrelated = self.commit("Not on main")
        self.local_git("checkout", "-q", "main")
        candidate = self.commit("PR merged after upstream run began")
        pr = {"merge_commit_sha": candidate, "merged_at": "2026-01-01T00:00:00Z",
              "base": {"ref": "main", "repo": {"full_name": release.REPO}}}
        pulls = {f"/commits/{candidate}/pulls": [pr]}
        auth = self.history(pulls=pulls)
        plan = release.resolve_plan(auth, candidate)
        artifact = Path("artifact")
        with patch.object(release, "read_build", return_value=plan) as build, \
             patch.object(release, "require_apk") as apk, patch.object(release.time, "sleep"):
            self.assertEqual(release.check_build(auth, artifact, self.base, candidate), plan)
            apk.assert_called_once_with(artifact / release.UNSIGNED, release.RELEASE_ID, plan["code"], plan["name"])
            apk.reset_mock()
            with self.assertRaisesRegex(release.InvalidRelease, "canonical publisher snapshot"):
                release.check_build(auth, artifact, self.base, self.base)
            with self.assertRaisesRegex(release.InvalidRelease, "publisher snapshot.*not an ancestor"):
                release.check_build(auth, artifact, unrelated, candidate)
            build.return_value = dict(plan, commit=self.base)
            with self.assertRaisesRegex(release.InvalidRelease, "packaged candidate.*not an ancestor"):
                release.check_build(auth, artifact, candidate, candidate)
            build.return_value = plan
            with self.assertRaisesRegex(release.InvalidRelease, "not the result of a merged main PR"):
                release.check_build(self.history(pulls={f"/commits/{candidate}/pulls": []}), artifact, self.base, candidate)
            newer = self.commit("Now the package is stale")
            with self.assertRaisesRegex(release.InvalidRelease, "no longer canonical main"):
                release.check_build(self.history(pulls=pulls), artifact, self.base, newer)
            apk.assert_not_called()

    def test_manifest_binds_exact_files_and_digest(self):
        tip = self.commit("Patch")
        plan = release.resolve_plan(self.history(), tip)
        artifact = Path("artifact")
        artifact.mkdir()
        apk = artifact / release.UNSIGNED
        apk.write_bytes(b"not an executable")
        manifest = artifact / release.MANIFEST
        data = {"plan": plan, "sha256": release.apk_digest(apk)}
        manifest.write_text(json.dumps(data))
        self.assertEqual(release.read_build(artifact), plan)
        for field, invalid in (("commit", "main"), ("code", True), ("name", "0.0.01"), ("bump", "PATCH")):
            manifest.write_text(json.dumps(dict(data, plan=dict(plan, **{field: invalid}))))
            with self.subTest(field=field), self.assertRaises(release.InvalidRelease):
                release.read_build(artifact)
        manifest.write_text(json.dumps(data))
        apk.write_bytes(b"different bytes")
        with self.assertRaisesRegex(release.InvalidRelease, "digest"):
            release.read_build(artifact)


class ApkMetadataTest(unittest.TestCase):
    def test_stage_unsigned_cli_takes_build_directory_before_output(self):
        argv = ["mobile_release.py", "stage-unsigned", "--version-code", "12345",
                "--version-name", "0.0.0-ci", "build/apk/release", "unsigned.apk"]
        with patch.object(release.sys, "argv", argv), patch.object(release, "stage_unsigned") as stage:
            release.main()
        stage.assert_called_once_with(Path("build/apk/release"), Path("unsigned.apk"), 12345, "0.0.0-ci")

    def test_rejects_embedded_vcs_information(self):
        with tempfile.TemporaryDirectory() as root:
            path = Path(root) / release.ASSET
            with zipfile.ZipFile(path, "w") as apk:
                apk.writestr("AndroidManifest.xml", b"fixture")
            release.require_no_vcs_metadata(path)
            with zipfile.ZipFile(path, "a") as apk:
                apk.writestr("META-INF/version-control-info.textproto", b"source-sha")
            with self.assertRaisesRegex(release.InvalidRelease, "VCS metadata"):
                release.require_no_vcs_metadata(path)


class TransportTest(unittest.TestCase):
    def test_short_page_with_continuation_stays_on_canonical_api_route(self):
        github = release.GitHub("disposable-token-fixture")
        github.opener = MagicMock()
        first, second = MagicMock(), MagicMock()
        first.__enter__.return_value.read.return_value = b'[{"tag_name":"unrelated"}]'
        first.__enter__.return_value.headers = {"Link": '<https://example.invalid/api?page=2>; rel="next"'}
        second.__enter__.return_value.read.return_value = b'[{"tag_name":"mobile-v4"}]'
        second.__enter__.return_value.headers = {"Link": '<https://example.invalid/api?page=1>; rel="prev"'}
        github.opener.open.side_effect = [first, second]
        self.assertEqual(list(github.all("/releases")), [{"tag_name": "unrelated"}, {"tag_name": "mobile-v4"}])
        self.assertEqual([c.args[0].full_url for c in github.opener.open.call_args_list],
                         [f"{release.API}/releases?per_page=100&page={p}" for p in (1, 2)])

    def test_fixed_upload_origin_and_streamed_length(self):
        github = release.GitHub("disposable-token-fixture")
        github.opener = MagicMock()
        response = github.opener.open.return_value.__enter__.return_value
        response.read.return_value = json.dumps({"state": "uploaded"}).encode()
        with tempfile.TemporaryFile() as apk:
            apk.write(b"abc")
            apk.seek(0)
            github.request(f"/releases/1/assets?name={release.ASSET}", method="POST", upload=apk)
            req = github.opener.open.call_args.args[0]
            self.assertEqual(req.full_url,
                             f"https://uploads.github.com/repos/Baizey/spofify-mobile/releases/1/assets?name={release.ASSET}")
            self.assertEqual(req.get_header("Content-length"), "3")
            self.assertIs(req.data, apk)
            self.assertEqual(req.get_header("Authorization"), "Bearer disposable-token-fixture")
        self.assertIsNone(release.NoRedirect().redirect_request(None, None, 302, None, {}, "https://example.invalid"))

    def test_latest_check_uses_token_and_validates_framing(self):
        github = release.GitHub("fixture-token")
        github.opener = MagicMock()
        response = github.opener.open.return_value.__enter__.return_value
        response.status, response.headers = 200, {}
        response.read.return_value = b"{}"
        github.request("/releases/latest")
        req = github.opener.open.call_args.args[0]
        self.assertEqual(req.full_url, "https://api.github.com/repos/Baizey/spofify-mobile/releases/latest")
        self.assertEqual(req.get_header("Authorization"), "Bearer fixture-token")
        response.read.assert_called_once_with(128 * 1024 + 1)
        response.read.return_value = b"{}" + b" " * (128 * 1024 - 2)
        self.assertEqual(github.request("/releases/latest"), {})
        response.read.return_value += b" "
        with self.assertRaisesRegex(release.InvalidRelease, "exceeded size limit"):
            github.request("/releases/latest")
        response.read.return_value = b'{"tag_name":"mobile-v1","\\u0074ag_name":"mobile-v2"}'
        with self.assertRaisesRegex(release.InvalidRelease, "Duplicate JSON key"):
            github.request("/releases/latest")


class DownloadTest(unittest.TestCase):
    tag = "mobile-v21"
    apk = b"synthetic APK bytes"
    cdn = "https://release-assets.githubusercontent.com/fixture?id=21"
    digest = "sha256:" + hashlib.sha256(apk).hexdigest()

    def setUp(self):
        self.opener = Mock()
        self.enterContext(patch.object(release.urllib.request, "build_opener", return_value=self.opener))

    def verify(self):
        release.verify_public_download(self.tag, len(self.apk), self.digest)

    def redirect(self, target, url=None):
        headers = Message()
        headers["Location"] = target
        return HTTPError(url or release.browser_url(self.tag), 302, "Found", headers, io.BytesIO())

    def response(self, data=None, **headers):
        response = io.BytesIO(self.apk if data is None else data)
        response.status = 200
        response.headers = {key.replace("_", "-"): value for key, value in headers.items()}
        return response

    def test_download_starts_from_canonical_url_and_follows_only_approved_cdn_anonymously(self):
        self.opener.open.side_effect = [self.redirect(self.cdn), self.response(Content_Length=str(len(self.apk)))]
        self.verify()
        requests = [call.args[0] for call in self.opener.open.call_args_list]
        self.assertEqual([req.full_url for req in requests], [release.browser_url(self.tag), self.cdn])
        for req in requests:
            self.assertEqual(req.get_method(), "GET")
            self.assertIsNone(req.get_header("Authorization"))
            self.assertIsNone(req.get_header("Cookie"))
            self.assertEqual(req.get_header("Accept"), "application/octet-stream")

    def test_rejects_unapproved_and_ambiguous_redirect_origins(self):
        for target in ("http://release-assets.githubusercontent.com/asset",
                       "https://release-assets.githubusercontent.com.evil.invalid/asset",
                       "https://example.invalid@release-assets.githubusercontent.com/asset",
                       "https://release-assets.githubusercontent.com:444/asset", "//release-assets.githubusercontent.com/asset",
                       "https://github.com/other", "/asset"):
            with self.subTest(target=target):
                self.opener.open.reset_mock()
                self.opener.open.side_effect = [self.redirect(target)]
                with self.assertRaisesRegex(release.InvalidRelease, "approved GitHub CDN"):
                    self.verify()
                self.assertEqual(self.opener.open.call_count, 1)

    def test_redirect_chain_is_bounded(self):
        self.opener.open.side_effect = [self.redirect(self.cdn) for _ in range(4)]
        with self.assertRaisesRegex(release.InvalidRelease, "exceeded redirect limit"):
            self.verify()
        self.assertEqual(self.opener.open.call_count, 4)
        self.opener.open.side_effect = [self.redirect(self.cdn + "x" * 8192)]
        with self.assertRaisesRegex(release.InvalidRelease, "Unsafe APK download redirect"):
            self.verify()

    def test_rejects_partial_and_ambiguous_body_headers(self):
        for pairs in ((('Content-Range', 'bytes 0-17/18'),),
                      (('Content-Encoding', 'identity'), ('Content-Encoding', 'identity')),
                      (('Content-Length', '18'), ('Content-Length', '18'))):
            response = self.response()
            response.headers = Message()
            for name, value in pairs:
                response.headers[name] = value
            self.opener.open.return_value = response
            with self.assertRaises(release.InvalidRelease):
                self.verify()

    def test_rejects_length_hash_and_encoding_mismatch(self):
        for data, headers, message in (
            (self.apk, {"Content_Length": "999"}, "Content-Length"),
            (self.apk, {"Content_Encoding": "gzip"}, "encoding"),
            (self.apk + b"X", {}, "exceeds the signed APK size"),
            (self.apk[:-1], {}, "size does not match"),
            (b"\x00" * len(self.apk), {}, "SHA-256 does not match"),
        ):
            with self.subTest(message=message):
                self.opener.open.return_value = self.response(data, **headers)
                with self.assertRaisesRegex(release.InvalidRelease, message):
                    self.verify()


class PublicationFixture:
    code = 21
    name = "0.1.1"
    tag = "mobile-v21"
    title = "Spofify Mobile 0.1.1"
    release_id = 7

    def __init__(self, apk_bytes, base, newer, commit):
        self.base, self.newer, self.commit = base, newer, commit
        self.main_commit = commit
        self.auth = Mock()
        self.auth.request.side_effect = self.auth_request
        self.auth.all.side_effect = self.auth_list
        self.repo = {"full_name": release.REPO, "private": False, "visibility": "public"}
        self.tags = [{"name": "mobile-v19"}, {"name": "mobile-v20"}]
        self.history = [mobile_release(20, "Spofify Mobile 0.1.0")]
        self.stale_after_upload = self.main_advances_after_tag = False
        self.created = self.uploaded = self.patched = False
        self.tagged = self.tag_exists = self.bad_created_ref = False
        self.race = self.late_semver_race = self.promotion_race = self.hide_latest = self.bad_tag_target = False
        self.bad_draft_title = self.bad_public_title = self.missing_draft = False
        self.apk_digest = hashlib.sha256(apk_bytes).hexdigest()
        self.expected_asset = {
            "name": release.ASSET, "state": "uploaded", "size": len(apk_bytes),
            "browser_download_url": f"https://github.com/Baizey/spofify-mobile/releases/download/{self.tag}/{release.ASSET}",
            "digest": "sha256:" + self.apk_digest,
        }
        self.draft_asset = copy.deepcopy(self.expected_asset)
        self.draft_asset["browser_download_url"] = "https://github.com/temporary-draft-url"
        self.extra_asset = False

    def record(self, *, draft):
        asset = self.draft_asset if draft else self.expected_asset
        assets = [asset] if self.uploaded else []
        if self.extra_asset and self.uploaded:
            assets += [asset]
        title = self.title
        if (draft and self.uploaded and self.bad_draft_title) or (not draft and self.bad_public_title):
            title = "Spofify Mobile 9.9.9"
        return {"id": self.release_id, "tag_name": self.tag, "name": title, "target_commitish": self.commit,
                "draft": draft, "prerelease": False, "assets": assets,
                "published_at": None if draft else "2026-01-03T00:00:00Z"}

    def auth_list(self, path):
        if path == "/tags":
            return self.tags + ([{"name": "mobile-v99"}] if self.race and self.created else []) + (
                [{"name": self.tag}] if self.tagged else [])
        if path == "/releases":
            return self.history + ([self.record(draft=not self.patched)] if self.created and not self.missing_draft else []) + (
                [mobile_release(17, "Spofify Mobile 0.2.0", published="2026-01-02T00:00:00Z")]
                if self.late_semver_race and self.tagged else []) + (
                [mobile_release(22, "Spofify Mobile 0.2.0")] if self.promotion_race and self.patched else [])
        raise AssertionError(f"Unexpected list: {path}")

    def auth_request(self, path, *, method="GET", payload=None, upload=None, missing=False):
        if method == "GET" and path == "":
            return self.repo
        if method == "GET" and path == "/git/ref/heads/main":
            moved = (self.uploaded and self.stale_after_upload) or (self.tagged and self.main_advances_after_tag)
            return commit_ref(release.MAIN, "b" * 40 if moved else self.main_commit)
        if method == "GET" and path in ("/git/ref/tags/mobile-v20", "/git/ref/tags/mobile-v17"):
            return commit_ref(path.replace("/git/ref/", "refs/"), self.base if path.endswith("20") else self.newer)
        if method == "GET" and path == "/releases/latest":
            return self.record(draft=False) if self.patched and not self.hide_latest else self.history[0]
        if method == "POST" and path == "/releases":
            assert payload == {"tag_name": self.tag, "name": self.title, "target_commitish": self.commit, "body": "",
                               "draft": True, "prerelease": False, "generate_release_notes": False,
                               "make_latest": "false"}, payload
            self.created = True
            return self.record(draft=True)
        if method == "POST" and path == f"/releases/{self.release_id}/assets?name={release.ASSET}":
            assert self.created and not self.uploaded
            assert hashlib.sha256(upload.read()).hexdigest() == self.apk_digest
            self.uploaded = True
            return self.draft_asset
        if method == "POST" and path == "/git/refs":
            assert self.uploaded and not self.tagged
            ref = f"refs/tags/{self.tag}"
            assert payload == {"ref": ref, "sha": self.commit}, payload
            if self.tag_exists:
                raise release.InvalidRelease("Reference already exists")
            self.tagged = True
            return {"ref": ref, "object": {"type": "commit", "sha": "d" * 40 if self.bad_created_ref else self.commit}}
        if path == f"/git/ref/tags/{self.tag}":
            assert self.tagged
            sha = "c" * 40 if self.patched and self.bad_tag_target else self.commit
            return {"ref": f"refs/tags/{self.tag}", "object": {"type": "commit", "sha": sha}}
        if path == f"/releases/{self.release_id}":
            if method == "PATCH":
                assert self.tagged
                assert payload == {"draft": False, "prerelease": False, "make_latest": "true"}, payload
                self.patched = True
            return self.record(draft=not self.patched)
        raise AssertionError(f"Unexpected authenticated request: {method} {path}")


class PublicationTest(GitTestCase):
    def setUp(self):
        super().setUp()
        newer = self.commit("Implementation")
        tip = self.commit("Tests")
        self.apk = Path.cwd() / release.ASSET
        self.apk.write_bytes(b"synthetic APK bytes")
        self.fixture = PublicationFixture(self.apk.read_bytes(), self.base, newer, tip)
        self.plan = release.resolve_plan(self.fixture.auth, tip)
        self.fixture.auth.request.reset_mock()
        self.output = self.enterContext(contextlib.redirect_stdout(io.StringIO()))
        self.enterContext(patch.object(release, "WAITS", (0, 0)))
        self.anchor = "a" * 64
        self.enterContext(patch.object(release, "signing_anchor", return_value=self.anchor))
        self.verify_apk = self.enterContext(patch.object(release, "verify_apk"))
        self.download = self.enterContext(patch.object(release, "verify_public_download"))
        self.download.side_effect = self.verify_download_after_promotion

    def verify_download_after_promotion(self, tag, size, digest):
        self.assertTrue(self.fixture.patched)
        self.assertEqual((tag, size, digest), (self.fixture.tag, self.apk.stat().st_size,
                                               "sha256:" + self.fixture.apk_digest))

    def publish(self):
        release.publish(self.fixture.auth, self.apk, self.plan)

    def rejected(self, reason, *, draft_created, patched=False):
        with self.assertRaisesRegex(release.InvalidRelease, reason):
            self.publish()
        self.assertEqual(self.fixture.created, draft_created)
        self.assertEqual(self.fixture.patched, patched)
        self.assertNotIn("Verified latest release and public APK", self.output.getvalue())

    def test_verified_stable_release(self):
        self.publish()
        self.assertTrue(self.fixture.tagged)
        self.assertTrue(self.fixture.patched)
        self.verify_apk.assert_called_once_with(self.apk, self.fixture.code, self.fixture.name, self.anchor)
        self.download.assert_called_once()
        self.assertIn("Verified latest release and public APK: mobile-v21", self.output.getvalue())

    def test_publish_cli_uses_one_authenticated_client_for_all_api_checks(self):
        token = "fixture-token"
        artifact = self.apk.parent / "artifact"
        artifact.mkdir()
        (artifact / release.UNSIGNED).write_bytes(self.apk.read_bytes())
        (artifact / release.MANIFEST).write_text(json.dumps({"plan": self.plan, "sha256": self.fixture.apk_digest}))
        argv = ["mobile_release.py", "publish", str(artifact), str(self.apk)]
        with patch.dict(release.os.environ, {release.TOKEN_ENV: token}), patch.object(release.sys, "argv", argv), \
             patch.object(release, "GitHub", return_value=self.fixture.auth) as api:
            release.main()
        api.assert_called_once_with(token)
        self.download.assert_called_once()

    def test_branch_name_is_not_a_packaged_commit(self):
        self.plan["commit"] = "main"
        self.rejected("exact Git commit SHA", draft_created=False)
        self.fixture.auth.request.assert_not_called()

    def test_private_repository_rejected_before_mutation(self):
        self.fixture.repo["private"] = True
        self.rejected("repository to be public", draft_created=False)

    def test_existing_tag_rejected_before_mutation(self):
        self.fixture.tags = [{"name": self.fixture.tag}]
        self.rejected(r"no longer matches.*'code': 22, 'name': '0\.1\.1'", draft_created=False)

    def test_absent_draft_digest_never_publishes(self):
        self.fixture.draft_asset.pop("digest")
        self.rejected("did not supply the APK digest", draft_created=True)
        self.assertFalse(self.fixture.tagged)
        self.download.assert_not_called()

    def test_wrong_draft_digest_never_publishes(self):
        self.fixture.draft_asset["digest"] = "sha256:" + "0" * 64
        self.rejected("digest is missing or mismatched", draft_created=True)

    def test_wrong_draft_size_never_publishes(self):
        self.fixture.draft_asset["size"] += 1
        self.rejected("size does not match", draft_created=True)

    def test_extra_asset_never_publishes(self):
        self.fixture.extra_asset = True
        self.rejected("exactly one asset", draft_created=True)

    def test_code_race_is_checked_again(self):
        self.fixture.race = True
        self.rejected(r"no longer matches.*'code': 100, 'name': '0\.1\.1'", draft_created=True)
        self.assertFalse(self.fixture.tagged)

    def test_semver_race_after_tag_creation_prevents_promotion(self):
        self.fixture.late_semver_race = True
        self.rejected(r"no longer matches.*'code': 21, 'name': '0\.2\.1'", draft_created=True)
        self.assertTrue(self.fixture.tagged)

    def test_stale_plan_does_not_create_draft(self):
        self.fixture.main_commit = self.commit("New main tip")
        self.rejected("no longer canonical main", draft_created=False)
        self.assertFalse(any(c.kwargs.get("method") in ("POST", "PATCH") for c in self.fixture.auth.request.call_args_list))

    def test_main_advancing_after_upload_leaves_only_a_reserved_draft(self):
        self.fixture.stale_after_upload = True
        self.rejected("no longer canonical main", draft_created=True)
        self.assertFalse(self.fixture.tagged)

    def test_main_advancing_after_tag_does_not_interrupt_promotion(self):
        self.fixture.main_advances_after_tag = True
        self.publish()
        self.assertTrue(self.fixture.patched)

    def test_release_overtaken_during_promotion_is_not_reported_as_success(self):
        self.fixture.promotion_race = True
        self.rejected("Published release is not ahead", draft_created=True, patched=True)
        self.download.assert_not_called()

    def test_draft_title_must_match_version_name(self):
        self.fixture.bad_draft_title = True
        self.rejected("Release title does not match", draft_created=True)
        self.assertFalse(self.fixture.tagged)

    def test_missing_reservation_prevents_tag_creation(self):
        self.fixture.missing_draft = True
        self.rejected("reserved draft is missing", draft_created=True)
        self.assertFalse(self.fixture.tagged)

    def test_unsigned_or_wrongly_signed_apk_never_mutates_github(self):
        self.verify_apk.side_effect = release.InvalidRelease("apksigner failed")
        self.rejected("apksigner failed", draft_created=False)
        self.fixture.auth.request.assert_not_called()

    def test_wrong_public_title_is_not_reported_as_success(self):
        self.fixture.bad_public_title = True
        self.rejected("Release title does not match", draft_created=True, patched=True)

    def test_tag_created_concurrently_is_not_reused(self):
        self.fixture.tag_exists = True
        self.rejected("Reference already exists", draft_created=True)

    def test_wrong_created_ref_is_not_promoted(self):
        self.fixture.bad_created_ref = True
        self.rejected("Release tag does not match", draft_created=True)

    def test_stale_public_latest_is_not_reported_as_success(self):
        self.fixture.hide_latest = True
        self.rejected("may already be public", draft_created=True, patched=True)

    def test_missing_public_digest_is_not_reported_as_success(self):
        self.fixture.expected_asset.pop("digest")
        self.rejected("digest is missing or mismatched", draft_created=True, patched=True)

    def test_wrong_public_download_url_is_not_reported_as_success(self):
        self.fixture.expected_asset["browser_download_url"] = "https://example.invalid/wrong.apk"
        self.rejected("Unexpected public APK download URL", draft_created=True, patched=True)

    def test_failed_anonymous_download_is_not_reported_as_success(self):
        self.download.side_effect = release.InvalidRelease("asset smoke failed")
        self.rejected("asset smoke failed", draft_created=True, patched=True)

    def test_wrong_public_tag_commit_is_not_reported_as_success(self):
        self.fixture.bad_tag_target = True
        self.rejected("does not point", draft_created=True, patched=True)


if __name__ == "__main__":
    unittest.main()
