"""Publish exactly one verified signed plugin bundle from its designated channel branch."""
import base64
import json
import os
from pathlib import Path
import re
import subprocess
import ssl
import sys
import tarfile

CHANNELS = {"unstable", "testing", "stable"}
SHA = re.compile(r"[0-9a-f]{40}")

def admission(repo, ref, sha, channel, server, evidence):
    if server != "https://github.com" or not re.fullmatch(r"Enginehost-project/enginehost-[\w-]+-plugin", repo):
        raise ValueError("Only canonical Enginehost GitHub plugin repositories publish")
    if channel not in CHANNELS or ref != f"refs/heads/{channel}" or not SHA.fullmatch(sha):
        raise ValueError("Channel must be the exact release branch and commit")
    if channel == "stable" and len(evidence.split()) < 5:
        raise ValueError("Stable requires actual on-device game verification evidence")

def inspect_bundle(bundle, envelope, sha):
    """Envelope must carry exactly the archive's signed manifest and JWS."""
    data = json.loads(envelope.read_text())
    if data.get("formatVersion") != 1 or len(data.get("bundles", [])) != 1:
        raise ValueError("Expected one versioned bundle envelope")
    entry = data["bundles"][0]
    with tarfile.open(bundle, "r:xz") as archive:
        manifest_bytes = archive.extractfile("enginehost-bundle.json").read()
        jws = archive.extractfile("enginehost-bundle.jws").read().decode("ascii").strip()
    if base64.b64decode(entry["manifestBase64"], validate=True) != manifest_bytes or entry.get("jws") != jws:
        raise ValueError("Envelope does not match the signed bundle")
    manifest = json.loads(manifest_bytes)
    if manifest.get("source", {}).get("commit") != sha:
        raise ValueError("Signed source commit does not match the release branch")
    if manifest.get("assetName") != bundle.name or not re.fullmatch(r"dev\.enginehost\.[\w.-]+", manifest.get("bundleId", "")):
        raise ValueError("Invalid signed bundle identity")
    return data, manifest

def gh(*args, check=True):
    result = subprocess.run(["gh", *args], text=True, capture_output=True)
    if check and result.returncode:
        raise RuntimeError(result.stderr)
    return result

def api(path):
    return json.loads(gh("api", path).stdout)

def absent(path):
    result = gh("api", path, check=False)
    if not result.returncode:
        return False
    if "HTTP 404" not in result.stderr:
        raise RuntimeError(result.stderr)
    return True

def main():
    repo = os.environ["GITHUB_REPOSITORY"]; ref = os.environ["GITHUB_REF"]; sha = os.environ["GITHUB_SHA"]
    channel = os.environ["CHANNEL"]; evidence = os.environ.get("DEVICE_EVIDENCE", "")
    admission(repo, ref, sha, channel, os.environ["GITHUB_SERVER_URL"], evidence)
    if api(f"repos/{repo}/git/ref/heads/{channel}")["object"]["sha"] != sha:
        raise ValueError("Release branch advanced")
    root = Path(os.environ["RELEASE_DIR"])
    (bundle,) = root.glob("*.enginehost.tar.xz")
    envelope = root / "enginehost-release.json"
    data, manifest = inspect_bundle(bundle, envelope, sha)
    certificate = root / "enginehost-signing-certificate.pem"
    if not certificate.is_file():
        raise ValueError("Missing committed signing certificate")
    # The accompanying certificate must be the leaf that signed the archive.
    header = data["bundles"][0]["jws"].split(".")[0]
    protected = json.loads(base64.urlsafe_b64decode(header + "=" * (-len(header) % 4)))
    pem = re.search(r"-----BEGIN CERTIFICATE-----.*?-----END CERTIFICATE-----", certificate.read_text(), re.S)
    if pem is None or ssl.PEM_cert_to_DER_cert(pem.group()) != base64.b64decode(protected["x5c"][0], validate=True):
        raise ValueError("Release certificate does not match the signed bundle")
    subprocess.run([sys.executable, str(Path(__file__).with_name("verify-engine-bundle.py")),
                    str(bundle), "--trust-dir", os.environ["TRUST_DIR"]], check=True)
    slug = manifest["bundleId"].removeprefix("dev.enginehost.").replace(".", "-")
    run = os.environ["GITHUB_RUN_ID"]
    if not re.fullmatch(r"[1-9][0-9]*", run):
        raise ValueError("Run ID is not an immutable workflow receipt")
    tag = f"{slug}-{channel}-run.{run}"
    if not absent(f"repos/{repo}/git/ref/tags/{tag}") or not absent(f"repos/{repo}/releases/tags/{tag}"):
        raise ValueError("Immutable channel receipt exists; refusing replacement")
    data["channel"] = channel
    envelope.write_text(json.dumps(data, sort_keys=True, indent=2) + "\n")
    if api(f"repos/{repo}/git/ref/heads/{channel}")["object"]["sha"] != sha:
        raise ValueError("Release branch advanced during verification")
    assets = [bundle, envelope, certificate]
    key = root / "enginehost-public-key.json"
    if key.is_file():
        assets.append(key)
    flags = ["--prerelease"] if channel != "stable" else []
    notes = f"Signed Enginehost bundle {manifest['bundleId']} from {channel} at {sha}, workflow run {run}."
    if channel == "stable":
        notes += f"\n\nHardware verification: {evidence}"
    # Create an immutable tag first, then a draft using that exact pre-existing tag.
    gh("api", "-X", "POST", f"repos/{repo}/git/refs", "-f", f"ref=refs/tags/{tag}", "-f", f"sha={sha}")
    created = json.loads(gh("api", "-X", "POST", f"repos/{repo}/releases",
        "-f", f"tag_name={tag}", "-f", f"target_commitish={sha}", "-F", "draft=true",
        "-F", f"prerelease={'true' if flags else 'false'}", "-f", f"name={manifest['bundleId']} ({channel})",
        "-f", f"body={notes}").stdout)
    if not created.get("draft") or created.get("tag_name") != tag:
        raise ValueError("Expected a new draft release")
    gh("release", "upload", tag, *(str(x) for x in assets), "-R", repo)
    # Read the draft by numeric ID (the tag endpoint may only return published releases).
    import hashlib
    draft = api(f"repos/{repo}/releases/{created['id']}")
    expected = {x.name:"sha256:" + hashlib.sha256(x.read_bytes()).hexdigest() for x in assets}
    actual = {a["name"]:a.get("digest") for a in draft["assets"]}
    if not draft.get("draft") or actual != expected or api(f"repos/{repo}/git/ref/tags/{tag}")["object"]["sha"] != sha:
        raise ValueError("Draft asset or source verification failed")
    if api(f"repos/{repo}/git/ref/heads/{channel}")["object"]["sha"] != sha:
        raise ValueError("Release branch advanced before publication")
    gh("api", "-X", "PATCH", f"repos/{repo}/releases/{created['id']}", "-F", "draft=false")
    print(f"Published immutable {channel} receipt {tag} at {sha}")

if __name__ == "__main__":
    main()
