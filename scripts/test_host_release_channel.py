"""No-network regressions for immutable build tags and fast-forward aliases."""
import importlib.util, json, subprocess, tempfile, unittest
from pathlib import Path
from unittest.mock import patch

spec = importlib.util.spec_from_file_location("release_channel", Path(__file__).resolve().parents[1] / "build-scripts/release_channel.py")
release = importlib.util.module_from_spec(spec)
spec.loader.exec_module(release)
OLD = "1" * 40
NEW = "2" * 40

def reply(obj=None, error=""):
    return subprocess.CompletedProcess([], int(bool(error)), json.dumps(obj), error)

class TagTests(unittest.TestCase):
    def test_nonforced_exact_ancestor(self):
        with patch.object(release, "gh", side_effect=[
            reply({"object":{"type":"commit","sha":OLD}}),
            reply({"status":"ahead","behind_by":0,"base_commit":{"sha":OLD},"merge_base_commit":{"sha":OLD}}),
            reply({}),
        ]) as gh:
            release.ensure_tag("testing",NEW,channel=True)
        self.assertIn("force=false", gh.call_args.args)
        self.assertNotIn("force=true",gh.call_args.args)

    def test_diverged_and_immutable_refuse(self):
        with patch.object(release,"gh",side_effect=[
            reply({"object":{"type":"commit","sha":OLD}}),
            reply({"status":"diverged","behind_by":1,"base_commit":{"sha":OLD},"merge_base_commit":{"sha":NEW}}),
        ]) as gh, self.assertRaises(SystemExit):
            release.ensure_tag("stable",NEW,channel=True)
        self.assertEqual(2,gh.call_count)
        with patch.object(release,"gh",return_value=reply({"object":{"type":"commit","sha":OLD}})) as gh, self.assertRaises(SystemExit):
            release.ensure_tag("v0.1.5-dev.44",NEW)
        self.assertEqual(1,gh.call_count)

    def test_read_failure_is_not_missing(self):
        with patch.object(release,"gh",return_value=reply(error="HTTP 403")) as gh, self.assertRaises(SystemExit):
            release.ensure_tag("stable",NEW,channel=True)
        self.assertEqual(1,gh.call_count)

    def test_missing_tag_is_created_and_identical_tag_not_updated(self):
        with patch.object(release,"gh",side_effect=[reply(error="HTTP 404"),reply({})]) as gh:
            release.ensure_tag("v0.1.5-dev.44",NEW)
        self.assertIn("POST",gh.call_args.args)
        with patch.object(release,"gh",return_value=reply({"object":{"type":"commit","sha":NEW}})) as gh:
            release.ensure_tag("stable",NEW,channel=True)
        self.assertEqual(1,gh.call_count)

    def test_existing_immutable_release_never_written(self):
        with tempfile.TemporaryDirectory() as tmp:
            root=Path(tmp)
            for name,path in release.ASSETS[:2]:
                dest=root/path; dest.parent.mkdir(parents=True,exist_ok=True); dest.write_bytes(name.encode())
            info={"commit":NEW,"versionName":"0.1.5-dev.44","versionCode":44,
                  "apkSha256":release.sha256(root/release.ASSETS[0][1]),
                  "debugApkSha256":release.sha256(root/release.ASSETS[1][1])}
            (root/"release-info.json").write_text(json.dumps(info))
            assets=[{"name":name,"digest":digest} for name,digest in release.asset_digests(root).items()]
            with patch.object(release,"gh") as gh, patch.object(release,"release_or_none",return_value={"assets":assets}), patch.object(release,"tag_commit",return_value=NEW):
                release.publish_build(tmp)
                gh.assert_not_called()
            assets[0]["digest"]="sha256:wrong"
            with patch.object(release,"gh") as gh, patch.object(release,"release_or_none",return_value={"assets":assets}), patch.object(release,"tag_commit",return_value=NEW), self.assertRaises(SystemExit):
                release.publish_build(tmp)
            gh.assert_not_called()

    def test_channel_stages_and_checks_hashes_before_replacing_canonical_assets(self):
        with tempfile.TemporaryDirectory() as tmp:
            root=Path(tmp)
            for name,path in release.ASSETS[:2]:
                dest=root/path; dest.parent.mkdir(parents=True,exist_ok=True); dest.write_bytes(name.encode())
            info={"commit":NEW,"versionName":"0.1.5-dev.44","versionCode":44,
                  "apkSha256":release.sha256(root/release.ASSETS[0][1]),
                  "debugApkSha256":release.sha256(root/release.ASSETS[1][1])}
            (root/"release-info.json").write_text(json.dumps(info))
            old=[{"id":i,"name":name,"digest":"old"} for i,(name,_) in enumerate(release.ASSETS,1)]
            staged=[{"id":i,"name":release.STAGED_PREFIX+name,"digest":digest}
                    for i,(name,digest) in enumerate(release.asset_digests(root).items(),10)]
            with patch.object(release,"gh") as gh, patch.object(release,"release_or_none",side_effect=[{"id":42,"assets":old},{"id":42,"assets":old+staged}]), patch.object(release,"ensure_tag"), patch.object(release,"tag_commit",return_value=NEW):
                release.publish_channel("testing",tmp)
                calls=[call.args for call in gh.call_args_list]
                self.assertEqual("upload",calls[0][1])
                self.assertEqual("name=release-info.json",calls[-2][-1])
                self.assertNotIn("release",calls[1])
            staged[0]["digest"]="sha256:wrong"
            with patch.object(release,"gh") as gh, patch.object(release,"release_or_none",side_effect=[{"id":42,"assets":old},{"id":42,"assets":old+staged}]), patch.object(release,"ensure_tag"), self.assertRaises(SystemExit):
                release.publish_channel("testing",tmp)
            self.assertEqual(1,gh.call_count)

if __name__=="__main__":
    unittest.main()
