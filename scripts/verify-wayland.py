#!/usr/bin/env python3
"""Observe the shared jME textures directly on a private Weston compositor."""
import argparse
from collections import Counter
import os
from pathlib import Path
import re
import subprocess
import tempfile
import time

from PIL import Image

ROOT = Path(__file__).resolve().parents[1]
FRAMES = [
    (160, 90, (255, 0, 0)),
    (160, 90, (0, 0, 255)),
    (80, 90, (0, 255, 0)),
    (160, 120, (255, 0, 255)),
    (120, 80, (0, 255, 255)),
]


def sample(image, scale, phase):
    w, h, color = FRAMES[phase]
    black = (0, 0, 0)
    points = {
        (w // 2, h // 2): color,
        (w // 4, h // 4): (255, 255, 0),
        (w // 4, 3 * h // 4): color,
        (w - 3, h - 3): color,
        (w + 3, 40): black,
        (40, h + 3): black,
        (240, 40): black if phase == 4 else (255, 255, 255),
    }
    if image.size != (640 * scale, 480 * scale):
        raise AssertionError(f"Unexpected compositor output size {image.size}")
    for (x, y), expected in points.items():
        actual = image.getpixel((x * scale, y * scale))[:3]
        if actual != expected:
            return f"phase {phase} at ({x}, {y}) expected {expected}, got {actual}"
    return None


def wait_for(path, process, timeout):
    deadline = time.monotonic() + timeout
    while not path.exists():
        if process.poll() is not None or time.monotonic() >= deadline:
            raise RuntimeError(f"Process stopped or timed out before {path.name}")
        time.sleep(0.05)


def stop(process):
    if process.poll() is None:
        process.terminate()
        try:
            process.wait(timeout=5)
        except subprocess.TimeoutExpired:
            process.kill()
            process.wait()


def check_trace(path):
    dump = subprocess.check_output(["apitrace", "dump", "--color=never", str(path)],
                                   text=True, timeout=30)
    calls = Counter()
    for line in dump.splitlines():
        match = re.match(r"^\d+ (\w+)\(", line)
        if not match:
            continue
        name = match.group(1)
        calls[name] += 1
        if name.startswith(("glReadPixels", "glReadnPixels", "glGetTexImage", "glGetnTexImage", "glGetTextureImage",
                            "glGetTextureSubImage", "glCopy", "glBlit", "glTexSubImage",
                            "glTextureSubImage", "glFinish", "glClientWaitSync")):
            raise AssertionError(f"Unexpected transfer or blocking call: {line[:200]}")
        if name == "glTexImage2D" and "pixels = NULL" not in line:
            raise AssertionError(f"Unexpected texture initialization: {line[:200]}")
    # Require evidence from both jME and Prism. A partial trace can hide a copy.
    draws = calls["glDrawRangeElements"]
    contexts = calls["eglCreateContext"]
    fences = calls["glFenceSync"]
    if draws < len(FRAMES) or calls["eglSwapBuffers"] == 0 or contexts < 3:
        raise AssertionError("Trace is missing jME draws, EGL contexts or Prism swaps")
    if contexts != calls["eglDestroyContext"]:
        raise AssertionError("Unbalanced EGL context lifetime")
    if fences < 2 * (draws + 1) or fences != calls["glWaitSync"] or fences != calls["glDeleteSync"]:
        raise AssertionError("Missing or unbalanced GL synchronization")
    print(f"PASS trace with {draws} jME draws, {fences} GPU waits and {contexts} EGL contexts")


def check(root, env, args):
    command = ["bash", "gradlew", "sharedTextureSmoke", "-Pwayland",
               f"-PinteropFxLib={args.lib.resolve()}", *args.gradle_args]
    if args.zink:
        command.append("-Pzink")
    if args.egltrace:
        command.append(f"-PeglTrace={args.egltrace.resolve(strict=True)}")
        env = dict(env, TRACE_FILE=str(root / "shared.trace"))
    with subprocess.Popen(command, cwd=ROOT, env=dict(env, JME_SHARED_CAPTURE=str(root))) as app:
        try:
            for phase in range(len(FRAMES)):
                wait_for(root / f"ready-{phase}", app, 180 if phase == 0 else 10)
                # The FX pulse may finish before the buffer reaches the compositor.
                deadline = time.monotonic() + 4
                while True:
                    subprocess.run(["weston-screenshooter"], check=True, env=env, cwd=root, timeout=5)
                    shot, = root.glob("wayland-screenshot*.png")
                    with Image.open(shot) as image:
                        mismatch = sample(image.convert("RGB"), args.scale, phase)
                    shot.unlink()
                    if mismatch is None:
                        break
                    if time.monotonic() >= deadline:
                        raise AssertionError(mismatch)
                    time.sleep(0.05)
                (root / f"resume-{phase}").touch()
            if app.wait(timeout=20) != 0:
                raise AssertionError("Shared texture test failed during shutdown")
        finally:
            stop(app)
    if args.egltrace:
        check_trace(root / "shared.trace")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--scale", type=int, choices=(1, 2), default=1)
    parser.add_argument("--zink", action="store_true")
    parser.add_argument("--egltrace", type=Path, help="path to the apitrace egltrace.so wrapper")
    parser.add_argument("lib", type=Path, help="Wayland-enabled OpenJFX SDK lib directory")
    parser.add_argument("gradle_args", nargs=argparse.REMAINDER)
    args = parser.parse_args()
    with tempfile.TemporaryDirectory(prefix="jme-weston-") as name:
        root = Path(name)
        env = dict(os.environ, XDG_RUNTIME_DIR=name, WAYLAND_DISPLAY="wayland-jme-test",
                   GDK_BACKEND="wayland", JME_SHARED_SCALE=str(args.scale))
        env.pop("DISPLAY", None)
        env.pop("WAYLAND_SOCKET", None)
        env.pop("GDK_SCALE", None)
        env.pop("GDK_DPI_SCALE", None)
        # Confine Weston's privileged capture protocol to this disposable server.
        command = ["weston", "--backend=headless", "--renderer=pixman", "--debug",
                   "--shell=kiosk-shell.so", "--no-config", "--idle-time=0",
                   "-S", env["WAYLAND_DISPLAY"], "--width=640", "--height=480",
                   f"--scale={args.scale}"]
        with subprocess.Popen(command, env=env, cwd=root) as server:
            try:
                wait_for(root / env["WAYLAND_DISPLAY"], server, 10)
                check(root, env, args)
            finally:
                stop(server)
        print(f"PASS 5 compositor frames at {args.scale}x, Zink requested = {args.zink}")


if __name__ == "__main__":
    main()
