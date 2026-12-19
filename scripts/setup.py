import secrets
from pathlib import Path

if __name__ == "__main__":
    with Path(".env").open("x") as f:
        for name in Path(".env.example").read_text().splitlines():
            if name and not name.startswith("#"):
                print(name.split("=")[0] + "=" + secrets.token_hex(32), file=f)
