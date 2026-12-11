"""Private POSIX bridge: framed input/control on stdin, raw PTY output on stdout."""
import errno
import fcntl
import os
import pty
import select
import signal
import struct
import sys
import termios
import time

FRAME = struct.Struct(">BI")
SIZE = struct.Struct(">HH")
MAX_INPUT = 16384
MAX_PENDING = 65536
stopping = False


def stop(_signum, _frame):
    global stopping
    stopping = True


def winsize(fd, rows, cols):
    if not (1 <= rows <= 500 and 1 <= cols <= 500):
        raise ValueError("Invalid terminal size")
    fcntl.ioctl(fd, termios.TIOCSWINSZ, struct.pack("HHHH", rows, cols, 0, 0))


def output(data):
    remaining = memoryview(data)
    while remaining and not stopping:
        remaining = remaining[os.write(1, remaining):]


def reap(child):
    done, status = os.waitpid(child, os.WNOHANG)
    return os.waitstatus_to_exitcode(status) if done else None


def signal_group(group, signum):
    if group is not None and group > 1 and group != os.getpgrp():
        try:
            os.killpg(group, signum)
        except (ProcessLookupError, PermissionError):
            pass


def main():
    shell, rows, cols = sys.argv[1], int(sys.argv[2]), int(sys.argv[3])
    if not os.path.isabs(shell) or not os.access(shell, os.X_OK):
        return 126
    child, master = pty.fork()
    if child == 0:
        try:
            winsize(0, rows, cols)
            os.execl(shell, os.path.basename(shell), "-i")
        except (OSError, ValueError):
            os._exit(126)

    for sig in (signal.SIGTERM, signal.SIGINT, signal.SIGHUP):
        signal.signal(sig, stop)
    os.set_blocking(master, False)
    frames = bytearray()
    pending = bytearray()
    exit_code = None
    eof = False
    exit_at = None
    try:
        while not stopping and not eof:
            readers = [master]
            if len(frames) + len(pending) < MAX_PENDING and exit_code is None:
                readers.append(0)
            readable, writable, _ = select.select(readers, [master] if pending else [], [], 0.1)
            if 0 in readable:
                chunk = os.read(0, 8192)
                if not chunk:
                    break
                frames.extend(chunk)
                while len(frames) >= FRAME.size:
                    opcode, length = FRAME.unpack_from(frames)
                    if (opcode == 0 and not 0 < length <= MAX_INPUT) or (
                        opcode == 1 and length != SIZE.size
                    ) or opcode not in (0, 1):
                        return 125
                    end = FRAME.size + length
                    if len(frames) < end:
                        break
                    data = frames[FRAME.size:end]
                    del frames[:end]
                    if opcode == 0:
                        pending.extend(data)
                    else:
                        winsize(master, *SIZE.unpack(data))
            if master in writable:
                try:
                    del pending[:os.write(master, pending)]
                except BlockingIOError:
                    pass
            if master in readable:
                try:
                    data = os.read(master, 8192)
                    if data:
                        output(data)
                    else:
                        eof = True
                except BlockingIOError:
                    pass
                except OSError as exc:
                    if exc.errno != errno.EIO:
                        raise
                    eof = True
            if exit_code is None:
                exit_code = reap(child)
                if exit_code is not None:
                    exit_at = time.monotonic()
            elif time.monotonic() - exit_at > 1:
                break
    except (BrokenPipeError, OSError, ValueError):
        return 125
    finally:
        try:
            foreground = os.tcgetpgrp(master)
        except OSError:
            foreground = None
        os.close(master)
        groups = {child, foreground}
        for group in groups:
            signal_group(group, signal.SIGHUP)
        if exit_code is None:
            for _ in range(15):
                exit_code = reap(child)
                if exit_code is not None:
                    break
                time.sleep(0.02)
        for group in groups:
            signal_group(group, signal.SIGKILL)
        if exit_code is None:
            _, status = os.waitpid(child, 0)
            exit_code = os.waitstatus_to_exitcode(status)
    return 128 - exit_code if exit_code < 0 else exit_code


if __name__ == "__main__":
    raise SystemExit(main())
