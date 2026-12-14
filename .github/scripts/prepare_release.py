import hashlib
import json
import os
import subprocess
import urllib.request


def sha256(path: str) -> str:
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(65536), b""):
            h.update(chunk)
    return h.hexdigest()


def main() -> None:
    token = os.environ["GH_TOKEN"]
    repo = os.environ["GITHUB_REPOSITORY"]
    headers = {"Authorization": f"Bearer {token}", "Accept": "application/vnd.github+json"}

    try:
        req = urllib.request.Request(
            f"https://api.github.com/repos/{repo}/releases/latest",
            headers=headers,
        )
        with urllib.request.urlopen(req, timeout=20) as r:
            rel = json.loads(r.read().decode())
    except Exception as exc:
        print("No previous release found:", exc)
        return

    asset_pairs = [
        ("app-debug.apk", "release_assets/app-debug.apk", "delta-universal.bsdiff"),
        ("jarvis-arm64-v8a.apk", "release_assets/jarvis-arm64-v8a.apk", "delta-arm64.bsdiff"),
        ("jarvis-armeabi-v7a.apk", "release_assets/jarvis-armeabi-v7a.apk", "delta-armeabi.bsdiff"),
    ]
    by_name = {a["name"]: a["browser_download_url"] for a in rel.get("assets", [])}
    notes_lines = []

    for prev_name, new_path, patch_name in asset_pairs:
        url = by_name.get(prev_name)
        if not url or not os.path.exists(new_path):
            continue
        prev_path = os.path.join("prev_assets", prev_name)
        print(f"Downloading previous {prev_name}...")
        subprocess.run(["curl", "-fsSL", "-o", prev_path, url], check=True)
        base_sha = sha256(prev_path)
        target_sha = sha256(new_path)
        if base_sha == target_sha:
            continue
        patch_path = os.path.join("release_assets", patch_name)
        subprocess.run(["bsdiff", prev_path, new_path, patch_path], check=True)
        psize = os.path.getsize(patch_path)
        print(f"Generated {patch_name}: {psize} bytes")
        notes_lines.append(
            f"Patch: base={base_sha} target={target_sha} asset={patch_name} size={psize}"
        )

    if notes_lines:
        with open("release_notes.txt", "a") as f:
            for line in notes_lines:
                f.write(line + "\n")


if __name__ == "__main__":
    main()
