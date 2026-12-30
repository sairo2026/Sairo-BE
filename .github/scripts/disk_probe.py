import mmap
import os
import random
import sys
import time


def main(device, group):
    with open(f"{group}/cgroup.procs", "w") as handle:
        handle.write(str(os.getpid()))
    fd = os.open(device, os.O_RDONLY | os.O_DIRECT)
    size = os.lseek(fd, 0, os.SEEK_END)
    page = mmap.mmap(-1, 8192)
    waits = []
    for _ in range(300):
        offset = random.randrange(size // 8192) * 8192
        started = time.perf_counter()
        os.preadv(fd, [page], offset)
        waits.append((time.perf_counter() - started) * 1000)
    waits.sort()
    block = mmap.mmap(-1, 1 << 20)
    total = 320
    started = time.perf_counter()
    for k in range(total):
        os.preadv(fd, [block], k << 20)
    rate = total * 1.048576 / (time.perf_counter() - started)
    print(
        f"디스크 8kB 임의 읽기 300번 최소 {waits[0]:.3f} 중앙 {waits[150]:.3f}"
        f" p95 {waits[285]:.3f}ms, 1MB 연속 읽기 {rate:.1f}MB/s"
    )
    sys.exit(0 if waits[150] >= 1.0 and rate <= 82 else 1)


if __name__ == "__main__":
    main(sys.argv[1], sys.argv[2])
