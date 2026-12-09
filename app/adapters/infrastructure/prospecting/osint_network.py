"""System DNS resolver adapter for passive Prospecto OSINT."""

from __future__ import annotations

import socket


class SystemDNSResolver:
    """Resolve public A/AAAA answers using the operating system resolver."""

    def resolve(self, domain: str) -> list[str]:
        answers = socket.getaddrinfo(domain, None, type=socket.SOCK_STREAM)
        return sorted({item[4][0] for item in answers})
