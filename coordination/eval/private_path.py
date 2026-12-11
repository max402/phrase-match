"""Guard for eval outputs: they quote the private phrase corpus, so they must never land in a Git checkout."""
import os, subprocess

def require_outside_git(path):
    """Exit unless `path` (file or directory, may not exist yet) resolves outside every Git worktree."""
    p = os.path.realpath(path)
    probe = p
    while not os.path.isdir(probe):
        parent = os.path.dirname(probe)
        if parent == probe: break
        probe = parent
    r = subprocess.run(["git", "-C", probe, "rev-parse", "--show-toplevel"], capture_output=True, text=True)
    if r.returncode == 0:
        raise SystemExit(f"refusing to write {path}: it is inside the Git checkout {r.stdout.strip()}, "
                         "and eval outputs quote the private corpus. Use a directory outside any repository.")
    return p
