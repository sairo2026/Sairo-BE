import mmap
import os
import random
import sys
import time


def measure(action):
    waits = []
    for _ in range(300):
        time.sleep(random.random() * 0.002)
        started = time.perf_counter()
        action()
        waits.append((time.perf_counter() - started) * 1000)
    return sorted(waits)


def show(name, waits):
    print(f"디스크 8kB {name} 300번 최소 {waits[0]:.3f} p5 {waits[15]:.3f} 중앙 {waits[150]:.3f} p95 {waits[285]:.3f}ms")


def main(device, folder, group):
    if group:
        with open(f"{group}/cgroup.procs", "w") as handle:
            handle.write(str(os.getpid()))
    page = mmap.mmap(-1, 8192)
    fd = os.open(device, os.O_RDONLY | os.O_DIRECT)
    size = os.lseek(fd, 0, os.SEEK_END)
    reads = measure(lambda: os.preadv(fd, [page], random.randrange(size // 8192) * 8192))
    show("임의 읽기", reads)
    path = os.path.join(folder, "disk-probe")
    block = mmap.mmap(-1, 1 << 20)
    out = os.open(path, os.O_RDWR | os.O_CREAT | os.O_DIRECT, 0o600)
    try:
        for k in range(16):
            os.pwritev(out, [block], k << 20)
        os.fsync(out)
        writes = measure(lambda: os.pwritev(out, [page], random.randrange(2048) * 8192))
    finally:
        os.close(out)
        os.unlink(path)
    show("임의 쓰기", writes)
    valid = reads[15] >= 1.0 and writes[15] >= 1.3
    if group:
        total = 960
        started = time.perf_counter()
        for k in range(total):
            os.preadv(fd, [block], k << 20)
        rate = total * 1.048576 / (time.perf_counter() - started)
        print(f"디스크 1MB 연속 읽기 {rate:.1f}MB/s")
        valid = valid and rate <= 82
    sys.exit(0 if valid else 1)


if __name__ == "__main__":
    main(*sys.argv[1:4])
