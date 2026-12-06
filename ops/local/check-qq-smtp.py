"""Check QQ SMTP TLS and login from a local .env without sending a message."""

import argparse
import smtplib
import ssl
from pathlib import Path


def settings(env_file: Path) -> dict[str, str]:
    result = {}
    for line in env_file.read_text(encoding="utf-8-sig").splitlines():
        name, separator, value = line.strip().partition("=")
        if separator and name.startswith("SMTP_"):
            value = value.strip()
            if len(value) >= 2 and value[0] == value[-1] and value[0] in "'\"":
                value = value[1:-1]
            result[name] = value
    return result


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--env-file", type=Path, default=Path(".env"))
    args = parser.parse_args()
    try:
        config = settings(args.env_file)
    except OSError:
        print("Unable to open the local SMTP configuration.")
        return 2

    if config.get("SMTP_ENABLED", "false").lower() != "true":
        print("SMTP is disabled.")
        return 0
    if (
        config.get("SMTP_HOST", "smtp.qq.com") != "smtp.qq.com"
        or config.get("SMTP_PORT", "465") != "465"
    ):
        print("The QQ check requires smtp.qq.com:465.")
        return 2
    username = config.get("SMTP_USERNAME", "")
    password = config.get("SMTP_PASSWORD", "")
    if not username or not password:
        print("SMTP_USERNAME and SMTP_PASSWORD are required in the local .env.")
        return 2

    try:
        with smtplib.SMTP_SSL(
            "smtp.qq.com", 465, timeout=10, context=ssl.create_default_context()
        ) as smtp:
            smtp.login(username, password)
    except smtplib.SMTPAuthenticationError:
        print("QQ SMTP authentication failed.")
        return 1
    except (OSError, smtplib.SMTPException):
        print("QQ SMTP connection or protocol check failed.")
        return 1

    print("QQ SMTP TLS and authentication verified.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
