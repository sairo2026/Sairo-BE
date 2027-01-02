import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import verify_rollback

if __name__ == "__main__":
    verify_rollback.MANIFEST, verify_rollback.CONFIG = sys.argv[1:3]
    verify_rollback.main(sys.argv[3:])
