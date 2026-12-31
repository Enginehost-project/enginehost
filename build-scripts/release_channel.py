"""The one release mechanism behind Enginehost's build history (mytop-project/tracker#122).

Ported from droidtop's build-scripts/release_channel.py (mytop-project/tracker#119):
same job, one script, two things it publishes from the same OUTPUTS/release-info.json.

  publish-build OUTPUTS
      Publishes the APKs and release-info.json under OUTPUTS to a brand new,
      permanent release tagged by this build's version
      (v<versionName>-dev.<run>). Never overwritten: a rebuild of the exact
      same commit reuses that tag only when all existing asset digests match.
      No versioned history or tag is deleted or replaced. Notes are generated from the commit subjects since
      the previous versioned release, grouped Added / Changed / Fixed
      (categorize_commits / render_sections -- the same grouping
      changelog-entry uses, one mechanism for both jobs).

  publish-latest OUTPUTS
      Publishes the APKs and release-info.json under OUTPUTS to the rolling
      "latest" release: the moving pointer AppUpdate.kt reads. This is a
      channel pointer, not history -- it is fine for it to move, as long as
      every version it ever pointed at also has a permanent release from
      publish-build above.

  changelog-entry FROM_COMMIT TO_COMMIT
      Prints a Keep a Changelog section body (### Added / ### Changed /
      ### Fixed) for the commits between FROM_COMMIT and TO_COMMIT. Not run
      by CI: cutting a real version is a deliberate, curated edit to
      CHANGELOG.md, so a person reads this output and rewrites it into plain
      language before it lands -- but the *grouping* is the one mechanism
      behind both documents.
"""

import hashlib
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile

REPO = os.environ.get("GITHUB_REPOSITORY", "Enginehost-project/enginehost")

# Published asset name -> path under OUTPUTS. Same layout the build job's
# artifact and the rolling "latest" release have always used.
ASSETS = [
    ("enginehost-latest.apk", "apk/release/app-release.apk"),
    ("enginehost-latest-debug.apk", "apk/debug/app-debug.apk"),
    ("release-info.json", "release-info.json"),
]
STAGED_PREFIX = "next."

# Every per-build history release's tag: v<enginehost.version>-dev.<run>.
# Never "latest": that is the one moving pointer and is excluded by not
# matching this pattern.
BUILD_TAG_RE = re.compile(r"^v(.+)-dev\.(\d+)$")

ADD_RE = re.compile(r"^(add|adds|added)\b", re.IGNORECASE)
FIX_RE = re.compile(r"^(fix|fixed|fixes)\b", re.IGNORECASE)
SECTION_ORDER = ("Added", "Changed", "Fixed")


def gh(*args, check=True):
    result = subprocess.run(["gh", *args], capture_output=True, text=True)
    if check and result.returncode != 0:
        sys.exit(f"gh {' '.join(args)} failed:\n{result.stderr}")
    return result


def gh_json(*args):
    return json.loads(gh("api", *args).stdout)


def sha256(path):
    digest = hashlib.sha256()
    with open(path, "rb") as f:
        for block in iter(lambda: f.read(1 << 20), b""):
            digest.update(block)
    return digest.hexdigest().upper()


def release_or_none(tag):
    result = gh("api", f"repos/{REPO}/releases/tags/{tag}", check=False)
    if result.returncode == 0:
        return json.loads(result.stdout)
    if "HTTP 404" in result.stderr:
        return None
    sys.exit(f"Could not read the {tag} release:\n{result.stderr}")


def clean_commit_subjects(raw_subjects):
    subjects = []
    for subject in raw_subjects:
        subject = subject.strip()
        if not subject or subject.lower().startswith("merge "):
            continue
        subjects.append(subject)
    return subjects


def categorize_commits(subjects):
    sections = {name: [] for name in SECTION_ORDER}
    for subject in subjects:
        if ADD_RE.match(subject):
            sections["Added"].append(subject)
        elif FIX_RE.match(subject):
            sections["Fixed"].append(subject)
        else:
            sections["Changed"].append(subject)
    return sections


def render_sections(sections):
    parts = []
    for name in SECTION_ORDER:
        items = sections.get(name) or []
        if items:
            parts.append(f"### {name}\n" + "\n".join(f"- {s}" for s in items))
    return "\n\n".join(parts)


def commits_between(previous_commit, commit):
    result = gh("api", f"repos/{REPO}/compare/{previous_commit}...{commit}", check=False)
    if result.returncode != 0:
        return None, result.stderr.strip()
    subjects = [
        entry["commit"]["message"].splitlines()[0]
        for entry in json.loads(result.stdout).get("commits", [])
    ]
    return clean_commit_subjects(subjects), None


def previous_build_release(exclude_tag):
    for release in gh_json(f"repos/{REPO}/releases?per_page=100"):
        tag = release["tag_name"]
        if tag != exclude_tag and BUILD_TAG_RE.match(tag):
            return tag, release["target_commitish"]
    return None, None


def build_notes(commit, previous_tag, previous_commit):
    if previous_commit is None:
        return "First release under per-build release history (mytop-project/tracker#122)."
    subjects, error = commits_between(previous_commit, commit)
    if error is not None:
        return f"Changes since {previous_tag}. (Commit list unavailable: {error})"
    if not subjects:
        return f"No user-visible changes since {previous_tag}."
    return render_sections(categorize_commits(subjects))


def changelog_entry(from_commit, to_commit):
    subjects, error = commits_between(from_commit, to_commit)
    if error is not None:
        sys.exit(f"Could not list commits between {from_commit} and {to_commit}: {error}")
    if not subjects:
        print("(no commits in this range)")
        return
    print(render_sections(categorize_commits(subjects)))


def _check_assets(outputs, info):
    if sha256(os.path.join(outputs, ASSETS[0][1])) != info["apkSha256"] or \
            sha256(os.path.join(outputs, ASSETS[1][1])) != info["debugApkSha256"]:
        sys.exit("The APKs do not match their release-info.json; refusing to publish")


def tag_commit(tag):
    result = gh("api", f"repos/{REPO}/git/ref/tags/{tag}", check=False)
    if result.returncode != 0:
        if "HTTP 404" in result.stderr:
            return None
        sys.exit(f"Could not read the {tag} tag:\n{result.stderr}")
    obj = json.loads(result.stdout)["object"]
    current = obj.get("sha", "")
    if obj.get("type") != "commit" or not re.fullmatch(r"[0-9a-f]{40}", current):
        sys.exit(f"Refusing to replace a non-commit tag: {tag}")
    return current


def ensure_tag(tag, commit, *, channel=False):
    if not re.fullmatch(r"[0-9a-f]{40}", commit):
        sys.exit("Release publication requires an exact commit SHA")
    old = tag_commit(tag)
    if old is None:
        gh("api", "-X", "POST", f"repos/{REPO}/git/refs",
           "-f", f"ref=refs/tags/{tag}", "-f", f"sha={commit}")
        return
    if old == commit:
        return
    if not channel:
        sys.exit(f"Refusing to replace immutable build tag {tag}")
    if tag not in ("unstable", "testing", "stable", "latest"):
        sys.exit(f"Not a channel alias: {tag}")
    comparison = gh_json(f"repos/{REPO}/compare/{old}...{commit}")
    if (comparison.get("status") != "ahead" or comparison.get("behind_by") != 0
            or comparison.get("base_commit", {}).get("sha") != old
            or comparison.get("merge_base_commit", {}).get("sha") != old):
        sys.exit(f"Refusing to move {tag}: {old} is not an ancestor of {commit}")
    gh("api", "-X", "PATCH", f"repos/{REPO}/git/refs/tags/{tag}",
       "-f", f"sha={commit}", "-F", "force=false")


def asset_digests(outputs):
    return {name: "sha256:" + sha256(os.path.join(outputs, source)).lower()
            for name, source in ASSETS}


def publish_build(outputs):
    with open(os.path.join(outputs, "release-info.json")) as f:
        info = json.load(f)
    _check_assets(outputs, info)
    commit = info["commit"]
    tag = f"v{info['versionName']}"
    if not BUILD_TAG_RE.fullmatch(tag):
        sys.exit("Invalid immutable build tag")
    previous = release_or_none(tag)
    if previous is not None:
        published = {asset["name"]: asset.get("digest") for asset in previous["assets"]}
        if tag_commit(tag) != commit or previous.get("draft") or published != asset_digests(outputs):
            sys.exit(f"Existing immutable release {tag} differs; refusing to replace it")
        print(f"Exact immutable build {tag} already published")
        return
    ensure_tag(tag, commit)
    previous_tag, previous_commit = previous_build_release(exclude_tag=tag)
    notes = build_notes(commit, previous_tag, previous_commit)
    with tempfile.TemporaryDirectory() as stage:
        files = []
        for name, source in ASSETS:
            shutil.copyfile(os.path.join(outputs, source), os.path.join(stage, name))
            files.append(os.path.join(stage, name))
        gh("release", "create", tag, *files, "--verify-tag", "--prerelease",
           "--title", f"Enginehost {tag}", "--notes", notes)
    print(f"Published {tag} at {commit}")


def publish_channel(channel, outputs):
    if channel not in ("unstable", "testing", "stable", "latest"):
        sys.exit(f"Unknown release channel: {channel}")
    with open(os.path.join(outputs, "release-info.json")) as f:
        info = json.load(f)
    _check_assets(outputs, info)
    commit = info["commit"]
    title = f"Enginehost — {channel} build"
    notes = (f"Automatically built from commit {commit} (build {info['versionCode']}). "
             "Both APKs are signed with the persistent Enginehost CI key. "
             "The updater verifies release-info.json before installation; permanent versioned builds remain unchanged.")
    flags = ["--prerelease"] if channel in ("unstable", "testing") else []
    previous = release_or_none(channel)
    # Advance only after independently proving ancestry; never force/delete a tag.
    ensure_tag(channel, commit, channel=True)
    with tempfile.TemporaryDirectory() as stage:
        if previous is None:
            files = []
            for name, source in ASSETS:
                path = os.path.join(stage, name)
                shutil.copyfile(os.path.join(outputs, source), path)
                files.append(path)
            gh("release", "create", channel, *files, "--verify-tag", "--title", title,
               "--notes", notes, *flags)
        else:
            # Stage new payloads first. Swap canonical assets one at a time and
            # release-info last, so an interrupted swap fails the updater digest check.
            for asset in previous["assets"]:
                if asset["name"] in {STAGED_PREFIX + name for name, _ in ASSETS}:
                    gh("api", "-X", "DELETE", f"repos/{REPO}/releases/assets/{asset['id']}")
            files = []
            for name, source in ASSETS:
                path = os.path.join(stage, STAGED_PREFIX + name)
                shutil.copyfile(os.path.join(outputs, source), path)
                files.append(path)
            gh("release", "upload", channel, *files)
            fresh = release_or_none(channel)
            if fresh is None or fresh["id"] != previous["id"]:
                sys.exit(f"Channel release changed while staging: {channel}")
            assets = {asset["name"]: asset for asset in fresh["assets"]}
            expected = asset_digests(outputs)
            if any(assets.get(STAGED_PREFIX + name, {}).get("digest") != digest for name, digest in expected.items()):
                sys.exit(f"Channel staged asset digests do not match: {channel}")
            if tag_commit(channel) != commit:
                sys.exit(f"Channel tag changed while staging: {channel}")
            for name, _ in ASSETS:
                if name in assets:
                    gh("api", "-X", "DELETE", f"repos/{REPO}/releases/assets/{assets[name]['id']}")
                gh("api", "-X", "PATCH", f"repos/{REPO}/releases/assets/{assets[STAGED_PREFIX + name]['id']}",
                   "-f", f"name={name}")
            gh("api", "-X", "PATCH", f"repos/{REPO}/releases/{fresh['id']}",
               "-f", f"name={title}", "-f", f"body={notes}",
               "-F", f"prerelease={'true' if flags else 'false'}")
    print(f"Updated the {channel} release to {commit}")


def publish_latest(outputs):
    publish_channel("latest", outputs)


def main(argv):
    if len(argv) == 2 and argv[0] == "publish-build":
        publish_build(argv[1])
    elif len(argv) == 2 and argv[0] == "publish-latest":
        publish_latest(argv[1])
    elif len(argv) == 3 and argv[0] == "publish-channel":
        publish_channel(argv[1], argv[2])
    elif len(argv) == 3 and argv[0] == "changelog-entry":
        changelog_entry(argv[1], argv[2])
    else:
        sys.exit(__doc__)


if __name__ == "__main__":
    main(sys.argv[1:])
