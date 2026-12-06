"""Converts fast/medium/heavy/ultra .pth files from the 'models' release to NCNN."""
import os
import re
import shutil
import subprocess
import sys

SLOTS = ("fast", "medium", "heavy", "ultra")


def convert(path, slot, assets):
    """Runs in its own process, so one bad model cannot stop the others."""
    import torch
    import pnnx
    from spandrel import ModelLoader

    info = ModelLoader().load_from_file(path)
    if info.scale != 4 or info.input_channels != 3 or info.output_channels != 3:
        sys.exit(f"needs a 4x color model, this one is {info.scale}x")
    pnnx.export(info.model.eval(), f"{slot}.pt", (torch.rand(1, 3, 64, 64),),
                (torch.rand(1, 3, 128, 96),))
    with open(f"{slot}.ncnn.param") as f:
        param = f.read()
    param = re.sub(r"\bin0\b", "data", param)
    param = re.sub(r"\bout0\b", "output", param)
    with open(os.path.join(assets, f"{slot}.param"), "w") as f:
        f.write(param)
    shutil.copy(f"{slot}.ncnn.bin", os.path.join(assets, f"{slot}.bin"))
    print("architecture:", info.architecture.name)


def main():
    assets = os.path.abspath("app/src/main/assets")
    script = os.path.abspath(__file__)
    work = "/tmp/own-pth"
    os.makedirs(work, exist_ok=True)
    repo = os.environ["GITHUB_REPOSITORY"]
    subprocess.run(["gh", "release", "download", "models", "-R", repo, "-D", work,
                    "-p", "*.pth", "-p", "credit.txt", "--clobber"])
    report = []
    for slot in SLOTS:
        path = os.path.join(work, slot + ".pth")
        if not os.path.exists(path):
            continue
        done = subprocess.run([sys.executable, script, path, slot, assets], cwd=work)
        report.append(f"{slot}.pth: " + ("added" if done.returncode == 0 else "FAILED, see log"))
    credit = os.path.join(work, "credit.txt")
    if os.path.exists(credit):
        with open(credit) as src, open(os.path.join(assets, "model_credit.txt"), "a") as out:
            out.write("\n" + src.read())
    with open(os.environ["GITHUB_STEP_SUMMARY"], "a") as f:
        f.write("\n\n".join(report or ["No .pth models found in the models release"]) + "\n")


if __name__ == "__main__":
    if len(sys.argv) == 4:
        convert(*sys.argv[1:])
    else:
        main()
