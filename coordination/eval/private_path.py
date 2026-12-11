"""Guard for eval outputs: they quote the private phrase corpus, so they must never land in a Git checkout."""
import os, subprocess

def require_outside_git(path):
    """Return the resolved `path` (symlinks followed, may not exist yet) if it is outside every Git worktree.
    Exits if it is inside one, or if Git cannot tell (fail closed). Write through the returned path."""
    p = os.path.realpath(path)
    probe = p
    while not os.path.isdir(probe):
        parent = os.path.dirname(probe)
        if parent == probe: raise SystemExit(f"refusing to write {path}: no existing parent directory")
        probe = parent
    try:
        # Clear inherited discovery limits and repository overrides so Git searches every parent directory.
        env = {k: v for k, v in os.environ.items() if not k.startswith("GIT_")}
        r = subprocess.run(["git", "-C", probe, "rev-parse", "--is-inside-work-tree", "--is-inside-git-dir"],
                           capture_output=True, text=True, timeout=30, env=env)
    except Exception as e:
        raise SystemExit(f"refusing to write {path}: cannot check whether it is in a Git checkout ({e})")
    if r.returncode == 0:
        raise SystemExit(f"refusing to write {path}: it resolves to {p}, inside a Git checkout, "
                         "and eval outputs quote the private corpus. Use a directory outside any repository.")
    if "not a git repository" not in r.stderr:
        raise SystemExit(f"refusing to write {path}: cannot check whether it is in a Git checkout ({r.stderr.strip()})")
    return p
