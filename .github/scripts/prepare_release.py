import concurrent.futures
import hashlib
import json
import os
import shutil
import subprocess
import urllib.request


def sha256(path: str) -> str:
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(65536), b""):
            h.update(chunk)
    return h.hexdigest()


def build_patch(pair: tuple[str, str, str], by_name: dict[str, str]) -> str | None:
    prev_name, new_path, patch_name = pair
    url = by_name.get(prev_name)
    if not url or not os.path.exists(new_path):
        return None
    prev_path = os.path.join("prev_assets", prev_name)
    print(f"Downloading previous {prev_name}...", flush=True)
    subprocess.run(["curl", "-fsSL", "--max-time", "90", "-o", prev_path, url], check=True)
    base_sha = sha256(prev_path)
    target_sha = sha256(new_path)
    if base_sha == target_sha:
        return None
    patch_path = os.path.join("release_assets", patch_name)
    try:
        subprocess.run(["bsdiff", prev_path, new_path, patch_path], check=True, timeout=90)
    except subprocess.TimeoutExpired:
        print(f"Skipping {patch_name}: major binary diff exceeded 90s budget; full ABI APK will be used.", flush=True)
        if os.path.exists(patch_path):
            os.remove(patch_path)
        return None
    psize = os.path.getsize(patch_path)
    new_size = os.path.getsize(new_path)
    if psize >= int(new_size * 0.75):
        print(f"Skipping {patch_name}: patch ({psize} B) >= 75% of APK ({new_size} B).", flush=True)
        os.remove(patch_path)
        return None
    print(f"Generated {patch_name}: {psize} bytes", flush=True)
    return f"Patch: base={base_sha} target={target_sha} asset={patch_name} size={psize}"


def main() -> None:
    if not shutil.which("bsdiff"):
        print("bsdiff binary not available; skipping delta patches.")
        return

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
        ("jarvis-arm64-v8a.apk", "release_assets/jarvis-arm64-v8a.apk", "delta-arm64.bsdiff"),
        ("jarvis-armeabi-v7a.apk", "release_assets/jarvis-armeabi-v7a.apk", "delta-armeabi.bsdiff"),
    ]
    by_name = {a["name"]: a["browser_download_url"] for a in rel.get("assets", [])}
    notes_lines: list[str] = []

    with concurrent.futures.ThreadPoolExecutor(max_workers=2) as pool:
        for line in pool.map(lambda p: build_patch(p, by_name), asset_pairs):
            if line:
                notes_lines.append(line)

    if notes_lines:
        with open("release_notes.txt", "a") as f:
            for line in notes_lines:
                f.write(line + "\n")


if __name__ == "__main__":
    main()
