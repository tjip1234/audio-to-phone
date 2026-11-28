#!/usr/bin/env python3
"""Feed laptop audio to the AudioLink transmitter phone over USB.

  adb reverse makes 127.0.0.1:50010 on the phone reach this script.
  Format: raw s16le, mono, 48 kHz (matches the app's 10 ms / 960-byte frames).

Usage:
  laptop/feed.py                          # system audio (what the laptop is playing)
  laptop/feed.py --source @DEFAULT_SOURCE@  # microphone
  laptop/feed.py --serial <adb serial>    # pick the phone when two are plugged in
"""
import argparse
import socket
import subprocess

PORT = 50010

ap = argparse.ArgumentParser()
ap.add_argument("--source", default="@DEFAULT_MONITOR@", help="PulseAudio/PipeWire source name")
ap.add_argument("--serial", help="adb serial of the transmitter phone")
args = ap.parse_args()

adb = ["adb"] + (["-s", args.serial] if args.serial else [])
subprocess.run(adb + ["reverse", f"tcp:{PORT}", f"tcp:{PORT}"], check=True)

srv = socket.create_server(("127.0.0.1", PORT))
print(f"Waiting for phone on tcp:{PORT} (source {args.source}) ...")
while True:
    conn, _ = srv.accept()
    conn.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
    print("Phone connected, streaming")
    rec = subprocess.Popen(
        ["parec", f"--device={args.source}", "--format=s16le", "--rate=48000",
         "--channels=1", "--latency-msec=10"],
        stdout=subprocess.PIPE)
    try:
        while chunk := rec.stdout.read1(960 * 2):
            conn.sendall(chunk)
    except (BrokenPipeError, ConnectionResetError):
        pass
    finally:
        rec.kill()
        conn.close()
        print("Phone disconnected")
