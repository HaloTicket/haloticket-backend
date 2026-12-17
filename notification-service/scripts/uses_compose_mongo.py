"""Read Compose JSON from stdin. Never print the connection string."""

import json
import sys
from urllib.parse import urlsplit

try:
    config = json.load(sys.stdin)["services"]["notification-service"]["environment"]
    uri = urlsplit(config["NOTIFICATION_MONGODB_URI"])
    if uri.scheme not in ("mongodb", "mongodb+srv") or not uri.hostname:
        raise ValueError
except (KeyError, TypeError, ValueError):
    sys.exit("Missing or invalid notification MongoDB configuration")

hosts = uri.netloc.rsplit("@", 1)[-1].lower().split(",")
local = any(host.split(":", 1)[0] == "mongodb" for host in hosts)
print("yes" if uri.scheme == "mongodb" and local else "no")
