"""Offline gate: no remote writes."""
import importlib.util, unittest, tempfile, json, base64, tarfile, io
from pathlib import Path
spec=importlib.util.spec_from_file_location("publisher",Path(__file__).with_name("publish-immutable-engine-channel.py"))
publisher=importlib.util.module_from_spec(spec);spec.loader.exec_module(publisher)
SHA="1"*40

class ImmutablePublisherTest(unittest.TestCase):
    def test_channel_branch_commit_and_host_match(self):
        publisher.admission("Enginehost-project/enginehost-example-plugin","refs/heads/testing",SHA,"testing","https://github.com","")
        for ref,sha,server in [("refs/heads/develop",SHA,"https://github.com"),("refs/heads/stable",SHA,"https://github.com"),("refs/heads/testing","latest","https://github.com"),("refs/heads/testing",SHA,"https://forgejo.invalid")]:
            with self.assertRaises(ValueError):
                publisher.admission("Enginehost-project/enginehost-example-plugin",ref,sha,"testing",server,"")
    def test_stable_is_not_automatic(self):
        with self.assertRaises(ValueError):
            publisher.admission("Enginehost-project/enginehost-example-plugin","refs/heads/stable",SHA,"stable","https://github.com","")
    def test_signed_source_and_envelope_crosscheck(self):
        with tempfile.TemporaryDirectory() as t:
            root=Path(t); bundle=root/"dev.enginehost.example.v1.enginehost.tar.xz"; env=root/"enginehost-release.json"
            body=json.dumps({"source":{"commit":SHA},"assetName":bundle.name,"bundleId":"dev.enginehost.example.v1"}).encode()
            with tarfile.open(bundle,"w:xz") as ar:
                for name,data in [("enginehost-bundle.json",body),("enginehost-bundle.jws",b"signed")]:
                    info=tarfile.TarInfo(name);info.size=len(data);ar.addfile(info,io.BytesIO(data))
            env.write_text(json.dumps({"formatVersion":1,"bundles":[{"manifestBase64":base64.b64encode(body).decode(),"jws":"signed"}]}))
            publisher.inspect_bundle(bundle,env,SHA)
            with self.assertRaises(ValueError): publisher.inspect_bundle(bundle,env,"2"*40)
            env.write_text(json.dumps({"formatVersion":1,"bundles":[{"manifestBase64":base64.b64encode(body).decode(),"jws":"tampered"}]}))
            with self.assertRaises(ValueError): publisher.inspect_bundle(bundle,env,SHA)
if __name__=="__main__":
    unittest.main()
