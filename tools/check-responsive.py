#!/usr/bin/env python3
"""Automated multi-viewport responsive check for all GGP.org frontends."""

from __future__ import annotations

import functools
import http.server
import json
import mimetypes
import os
import socketserver
import sys
import threading
import time
from pathlib import Path
from typing import Dict, List, Tuple

from playwright.sync_api import Page, Route, sync_playwright

GGP_ROOT = Path(__file__).resolve().parents[2]
CHROME_PATH = "/usr/bin/google-chrome"

APPS = {
    "website": {
        "dist": GGP_ROOT / "ggp-website" / "web" / "dist",
        "spa_prefixes": ("/view/", "/kiosk/", "/docs/", "/developers/", "/researchers/", "/formats/", "/services/", "/cs227b/"),
        "routes": [
            "/",
            "/view/tiltyard/matches/",
            "/view/tiltyard/live/",
            "/view/tiltyard/players/",
            "/view/tiltyard/games/",
            "/view/tiltyard/reports/",
            "/kiosk/",
            "/developers/",
            "/researchers/analysis_gettingStarted.html",
        ],
    },
    "repository": {
        "dist": GGP_ROOT / "ggp-repository" / "ui" / "dist",
        "spa_prefixes": (),
        "routes": ["/"],
    },
    "tiltyard": {
        "dist": GGP_ROOT / "ggp-tiltyard" / "ui" / "dist",
        "spa_prefixes": (),
        "routes": ["/#play"],
    },
}

VIEWPORTS = [
    ("mobile-se", 375, 812, True),
    ("mobile", 390, 844, True),
    ("tablet", 768, 1024, False),
    ("desktop", 1440, 900, False),
]

MOCK_METADATA = {
    "ticTacToe": {
        "gameName": "Tic-Tac-Toe",
        "numRoles": 2,
        "roleNames": ["xplayer", "oplayer"],
        "version": 0,
        "stylesheet": "ticTacToe.xsl",
        "rulesheet": "ticTacToe.kif",
        "user_interface": "ticTacToe.js",
        "curator": "ggp-org",
    },
    "chess": {
        "gameName": "Chess",
        "numRoles": 2,
        "roleNames": ["white", "black"],
        "version": 0,
        "stylesheet": "chess.xsl",
        "rulesheet": "chess.kif",
        "curator": "ggp-org",
    },
}

MOCK_XSL = """<?xml version="1.0" encoding="UTF-8"?>
<xsl:stylesheet version="1.0" xmlns:xsl="http://www.w3.org/1999/XSL/Transform">
  <xsl:template match="/">
    <div>
      <style type="text/css">
        table.board { border-collapse: collapse; }
        td.cell { width: 133.2px; height: 133.2px; border: 2px solid #000; text-align: center; font-size: 48px; }
      </style>
      <table class="board">
        <tr><td class="cell" id="cell_11">X</td>
            <td class="cell" id="cell_12">O</td>
            <td class="cell" id="cell_13"></td></tr>
        <tr><td class="cell" id="cell_21"></td>
            <td class="cell" id="cell_22">X</td>
            <td class="cell" id="cell_23"></td></tr>
        <tr><td class="cell" id="cell_31">O</td>
            <td class="cell" id="cell_32"></td>
            <td class="cell" id="cell_33">X</td></tr>
      </table>
    </div>
  </xsl:template>
</xsl:stylesheet>
"""


class SpaHandler(http.server.SimpleHTTPRequestHandler):
    spa_prefixes: Tuple[str, ...] = ()

    def log_message(self, format: str, *args) -> None:  # noqa: A002
        return

    def end_headers(self) -> None:
        clean = self.path.split("?", 1)[0].split("#", 1)[0]
        if clean == "/ggp-sandbox.html" or clean == "/ggp-sandbox.js":
            self.send_header(
                "Content-Security-Policy",
                "default-src 'none'; img-src https: data:; style-src 'unsafe-inline'; script-src 'self' 'unsafe-eval'; frame-ancestors 'self'",
            )
            self.send_header("X-Frame-Options", "SAMEORIGIN")
            self.send_header("Cross-Origin-Resource-Policy", "cross-origin")
        elif clean.endswith(".html") or clean == "/" or "." not in Path(clean).name:
            self.send_header(
                "Content-Security-Policy",
                "default-src 'self'; script-src 'self'; style-src 'self' 'unsafe-inline'; img-src 'self' https: data:; connect-src 'self' http://127.0.0.1:* https://*.ggp.org; frame-src 'self' https: blob:; object-src 'none'; base-uri 'none'; frame-ancestors 'none'",
            )
            self.send_header("X-Frame-Options", "DENY")
            self.send_header("Cross-Origin-Resource-Policy", "same-origin")
        super().end_headers()

    def translate_path(self, path: str) -> str:
        clean = path.split("?", 1)[0].split("#", 1)[0]
        fs_path = Path(super().translate_path(clean))
        if fs_path.is_file():
            return str(fs_path)
        if any(clean.startswith(prefix) for prefix in self.spa_prefixes):
            return str(Path(self.directory) / "index.html")
        if clean == "/" or "." not in Path(clean).name:
            idx = Path(self.directory) / "index.html"
            if idx.is_file():
                return str(idx)
        return str(fs_path)


class ReuseTCPServer(socketserver.ThreadingMixIn, socketserver.TCPServer):
    allow_reuse_address = True
    daemon_threads = True


def start_static_server(dist_dir: Path, spa_prefixes: Tuple[str, ...]) -> Tuple[ReuseTCPServer, int]:
    if not dist_dir.is_dir():
        raise FileNotFoundError(f"Built dist directory missing: {dist_dir}")
    handler_cls = type(
        "AppSpaHandler",
        (SpaHandler,),
        {"spa_prefixes": spa_prefixes},
    )
    bound_handler = functools.partial(handler_cls, directory=str(dist_dir))
    server = ReuseTCPServer(("127.0.0.1", 0), bound_handler)
    port = server.server_address[1]
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    return server, port


def mock_external(route: Route) -> None:
    url = route.request.url
    req_origin = route.request.headers.get("origin")
    headers = (
        {"access-control-allow-origin": req_origin, "access-control-allow-credentials": "true"}
        if req_origin
        else {"access-control-allow-origin": "*"}
    )

    if "/api/catalog" in url:
        catalog_games = [
            {
                "repo": "base",
                "key": "ticTacToe",
                "rank": 1,
                "matches": 9412,
                **MOCK_METADATA["ticTacToe"],
            },
            {
                "repo": "base",
                "key": "chess",
                "rank": 2,
                "matches": 1842,
                **MOCK_METADATA["chess"],
            },
            {
                "repo": "dresden",
                "key": "tictactoelargesuicide_variant_with_extra_rules",
                "gameName": "tictactoelargesuicide_variant_with_extra_rules",
                "numRoles": 2,
                "roleNames": ["xplayer", "oplayer"],
                "rulesheet": "game.kif",
                "rank": 3,
                "matches": 611,
            },
        ]
        route.fulfill(
            status=200,
            headers=headers,
            content_type="application/json",
            body=json.dumps({"games": catalog_games}),
        )
        return

    if url.startswith("http://127.0.0.1:"):
        route.continue_()
        return

    if "/events/" in url or "/stream" in url or "text/event-stream" in route.request.headers.get("accept", ""):
        route.fulfill(
            status=200,
            headers={**headers, "cache-control": "no-cache"},
            content_type="text/event-stream",
            body=": ok\n\n",
        )
    elif "/statistics/" in url and "/overall" in url:
        route.fulfill(
            status=200,
            headers=headers,
            content_type="application/json",
            body=json.dumps({
                "matches": 444343,
                "matchesFinished": 437091,
                "observedGames": [
                    "https://games.ggp.org/base/games/ticTacToe/v0/",
                    "https://games.ggp.org/base/games/chess/v0/",
                    "https://games.ggp.org/dresden/games/tictactoelargesuicide_variant_with_extra_rules/v0/",
                ],
                "observedPlayers": ["Sancho", "WoodStock_v2", "Random"],
                "eloRank": {"Sancho": 1842.4, "WoodStock_v2": 1715.1, "Random": 1203.0},
                "agonScaledSkill": {"Sancho": 0.94, "WoodStock_v2": 0.81, "Random": 0.12},
                "averageScore": {
                    "Sancho": [78.4, 2410],
                    "WoodStock_v2": [64.2, 1185],
                    "Random": [21.9, 5320],
                },
            }),
        )
    elif "/reports/host/" in url:
        route.fulfill(
            status=200,
            headers=headers,
            content_type="application/json",
            body=json.dumps({
                "host": "tiltyard",
                "hashedMatchHostPK": "a03a7d79a12b34c56d78e90f1234567890abcdef",
                "generatedAt": 1700001000000,
                "windowDays": 7,
                "totalMatches": 1248,
                "abortedMatches": 19,
                "abandonedMatches": 4,
                "scrambledMatches": 1248,
                "latestStartTime": 1700000600000,
                "uniqueGames": 42,
                "uniquePlayers": 16,
                "playerHours": 182.5,
            }),
        )
    elif "/query/filterActiveSet," in url:
        route.fulfill(
            status=200,
            headers=headers,
            content_type="application/json",
            body=json.dumps({
                "queryMatches": [
                    "https://matches.ggp.org/matches/deadbeef1234/",
                    "https://matches.ggp.org/matches/deadbeef5678/",
                ]
            }),
        )
    elif "/games/metadata" in url:
        route.fulfill(status=200, headers=headers, content_type="application/json", body=json.dumps(MOCK_METADATA))
    elif "/query/filter," in url or "/api/search/matches" in url:
        matches = [
            {
                "matchURL": "https://matches.ggp.org/matches/deadbeef1234/",
                "matchId": "tiltyard.ticTacToe.123",
                "gameMetaURL": "https://games.ggp.org/base/games/ticTacToe/v0/",
                "playerNamesFromHost": ["Sancho", "Random"],
                "goalValues": [100, 0],
                "isCompleted": True,
                "startTime": 1700000000000,
                "matchLength": 9,
            },
            {
                "matchURL": "https://matches.ggp.org/matches/deadbeef5678/",
                "matchId": "tiltyard.connect4.124",
                "gameMetaURL": "https://games.ggp.org/base/games/connectFourLarge/v0/",
                "playerNamesFromHost": ["Sancho161b", "WoodStock_v2"],
                "goalValues": [50, 50],
                "isCompleted": True,
                "startTime": 1700000300000,
                "matchLength": 34,
            },
            {
                "matchURL": "https://matches.ggp.org/matches/deadbeef9012/",
                "matchId": "tiltyard.chess.125",
                "gameMetaURL": "https://games.ggp.org/dresden/games/tictactoelargesuicide_variant_with_extra_rules/v0/",
                "playerNamesFromHost": ["AlphaPlayer", "BetaPlayer"],
                "goalValues": [],
                "isCompleted": False,
                "isAborted": True,
                "startTime": 1700000600000,
                "matchLength": 3,
            },
        ]
        body = {"matches": matches} if "/api/search/matches" in url else {"queryCursor": "", "queryMatches": matches}
        route.fulfill(status=200, headers=headers, content_type="application/json", body=json.dumps(body))
    elif url.endswith(".xsl"):
        route.fulfill(status=200, headers=headers, content_type="application/xml", body=MOCK_XSL)
    elif url.endswith(".kif"):
        route.fulfill(status=200, headers=headers, content_type="text/plain", body="(role xplayer) (role oplayer)")
    elif "/api/status" in url or "/api/players" in url or "/api/games" in url or "/api/matches" in url:
        payload = {"status": "ok", "activeMatches": 0, "players": [], "games": list(MOCK_METADATA.values()), "matches": []}
        route.fulfill(status=200, headers=headers, content_type="application/json", body=json.dumps(payload))
    else:
        route.fulfill(status=200, headers=headers, content_type="application/json", body="{}")


def check_box_in_viewport(page: Page, selector: str, vw: int, label: str) -> List[str]:
    info = page.evaluate(
        """(sel) => {
            const el = document.querySelector(sel);
            if (!el) return null;
            const r = el.getBoundingClientRect();
            return { left: r.left, right: r.right, width: r.width, height: r.height };
        }""",
        selector,
    )
    if not info:
        return [f"{label}: element {selector} not found"]
    errs = []
    if info["width"] <= 0 or info["height"] <= 0:
        errs.append(f"{label}: element {selector} has zero size ({info})")
    if info["left"] < -1 or info["right"] > vw + 1:
        errs.append(f"{label}: {selector} overflows viewport [0, {vw}] (left={info['left']:.1f}, right={info['right']:.1f})")
    return errs


def run_checks() -> int:
    t0 = time.monotonic()
    mimetypes.add_type("application/javascript", ".js")
    servers: Dict[str, Tuple[ReuseTCPServer, int]] = {}
    failures: List[str] = []
    total_checks = 0

    try:
        for app_name, cfg in APPS.items():
            servers[app_name] = start_static_server(cfg["dist"], cfg["spa_prefixes"])

        with sync_playwright() as p:
            browser = p.chromium.launch(executable_path=CHROME_PATH, args=["--no-sandbox"])
            context = browser.new_context()
            context.route("**/*", mock_external)

            for vp_name, vw, vh, is_mobile in VIEWPORTS:
                page = context.new_page()
                page.set_viewport_size({"width": vw, "height": vh})
                console_errors: List[str] = []
                page.on("pageerror", lambda err: console_errors.append(str(err)))
                page.on(
                    "console",
                    lambda msg: console_errors.append(msg.text) if msg.type == "error" else None,
                )

                for app_name, cfg in APPS.items():
                    _, port = servers[app_name]
                    for route in cfg["routes"]:
                        console_errors.clear()
                        label = f"{app_name}{route}@{vp_name}({vw}x{vh})"
                        total_checks += 1
                        page.goto(f"http://127.0.0.1:{port}{route}", wait_until="networkidle")
                        page.wait_for_timeout(120)

                        metrics = page.evaluate(
                            """() => {
                                const header = document.querySelector('header.ggp-header');
                                const hr = header ? header.getBoundingClientRect() : { height: 0 };
                                return {
                                    scrollWidth: document.documentElement.scrollWidth,
                                    innerWidth: window.innerWidth,
                                    headerHeight: hr.height,
                                    isWide: header ? header.classList.contains('is-wide') : false,
                                };
                            }"""
                        )

                        route_errs: List[str] = []
                        if console_errors:
                            route_errs.append(f"console/page errors: {console_errors}")
                        if metrics["scrollWidth"] > metrics["innerWidth"] + 1:
                            route_errs.append(
                                f"horizontal overflow: scrollWidth={metrics['scrollWidth']} > innerWidth={metrics['innerWidth']}"
                            )
                        max_h = 68 if is_mobile else 76
                        if metrics["headerHeight"] > max_h:
                            route_errs.append(
                                f"header too tall (multi-row?): {metrics['headerHeight']:.1f}px > {max_h}px"
                            )

                        if is_mobile:
                            if metrics["isWide"]:
                                route_errs.append("expected collapsed mobile header (.is-wide should be absent)")
                            # Open and verify popover navigation menu stays on-screen
                            page.click(".ggp-menu-btn")
                            page.wait_for_timeout(60)
                            route_errs.extend(check_box_in_viewport(page, ".ggp-nav-list", vw, f"{label} menu"))
                            page.keyboard.press("Escape")
                            page.wait_for_timeout(40)

                            # Open and verify full-screen mobile search sheet
                            page.click(".ggp-omni-mobile-trigger")
                            page.wait_for_timeout(80)
                            route_errs.extend(check_box_in_viewport(page, ".ggp-omni-sheet", vw, f"{label} sheet"))
                            font_px = page.evaluate(
                                """() => {
                                    const inp = document.querySelector('.ggp-omni-sheet-input');
                                    return inp ? parseFloat(getComputedStyle(inp).fontSize) : 0;
                                }"""
                            )
                            if font_px < 16:
                                route_errs.append(f"mobile search font too small ({font_px}px < 16px)")
                            page.fill(".ggp-omni-sheet-input", "ticTacToe")
                            page.wait_for_timeout(120)
                            if page.locator(".ggp-omni-sheet .ggp-omni-item").count() == 0:
                                route_errs.append("mobile search returned 0 items for 'ticTacToe'")
                            route_errs.extend(check_box_in_viewport(page, ".ggp-omni-sheet .ggp-omni-item", vw, f"{label} result"))
                            page.click(".ggp-omni-sheet-close")
                            page.wait_for_timeout(40)
                            if vp_name == "mobile" and app_name == "website" and route == "/kiosk/":
                                page.wait_for_timeout(300)
                                box = page.evaluate(
                                    """() => {
                                        const f = document.querySelector('iframe.ggp-sandbox-iframe');
                                        if (!f) return null;
                                        const r = f.getBoundingClientRect();
                                        return { width: r.width, height: r.height };
                                    }"""
                                )
                                if not box or box["height"] < 260 or box["height"] > 385:
                                    route_errs.append(
                                        f"mobile kiosk board not proportionally square (box={box}, expected height 260..385px)"
                                    )
                            if app_name == "repository" and route == "/":
                                row_heights = page.evaluate(
                                    """() => Array.from(document.querySelectorAll('.repo-compact-table tbody tr'))
                                        .map((tr) => tr.getBoundingClientRect().height)"""
                                )
                                if len(row_heights) < 3:
                                    route_errs.append(f"expected >=3 catalog rows on mobile repository, got {len(row_heights)}")
                                elif max(row_heights) > 46:
                                    route_errs.append(
                                        f"mobile repository rows too tall (multi-line?): max={max(row_heights):.1f}px > 46px"
                                    )
                            if app_name == "website" and route == "/view/tiltyard/matches/":
                                row_info = page.evaluate(
                                    """() => Array.from(document.querySelectorAll('.ggp-matches-table tbody tr'))
                                        .map((tr) => ({
                                            height: tr.getBoundingClientRect().height,
                                            playersText: (tr.querySelector('.ggp-match-mobile-players')?.textContent || '').trim(),
                                            matchId: (tr.querySelector('.ggp-match-id')?.textContent || '').trim()
                                        }))"""
                                )
                                if len(row_info) < 3:
                                    route_errs.append(f"expected >=3 match rows on mobile matches page, got {len(row_info)}")
                                elif max(r["height"] for r in row_info) > 58:
                                    route_errs.append(
                                        f"mobile matches rows too tall: max={max(r['height'] for r in row_info):.1f}px > 58px"
                                    )
                                elif any(not r["playersText"] for r in row_info):
                                    route_errs.append("mobile matches rows missing visible players summary")
                                elif any(not r["matchId"].startswith("#") or len(r["matchId"]) < 7 for r in row_info):
                                    route_errs.append(f"mobile matches rows missing short #id tag: {row_info}")
                            elif app_name == "website" and route == "/view/tiltyard/live/":
                                row_info = page.evaluate(
                                    """() => Array.from(document.querySelectorAll('.ggp-live-table tbody tr'))
                                        .map((tr) => ({
                                            height: tr.getBoundingClientRect().height,
                                            matchId: (tr.querySelector('.ggp-match-id')?.textContent || '').trim()
                                        }))"""
                                )
                                if len(row_info) < 2:
                                    route_errs.append(f"expected >=2 live rows on mobile live page, got {len(row_info)}")
                                elif max(r["height"] for r in row_info) > 64:
                                    route_errs.append(
                                        f"mobile live rows too tall: max={max(r['height'] for r in row_info):.1f}px > 64px"
                                    )
                                elif any(not r["matchId"].startswith("#") for r in row_info):
                                    route_errs.append(f"mobile live rows missing short #id tag: {row_info}")
                            elif app_name == "website" and route == "/view/tiltyard/players/":
                                row_heights = page.evaluate(
                                    """() => Array.from(document.querySelectorAll('.ggp-players-table tbody tr'))
                                        .map((tr) => tr.getBoundingClientRect().height)"""
                                )
                                if len(row_heights) < 3:
                                    route_errs.append(f"expected >=3 player rows on mobile players page, got {len(row_heights)}")
                                elif max(row_heights) > 58:
                                    route_errs.append(
                                        f"mobile players rows too tall: max={max(row_heights):.1f}px > 58px"
                                    )
                            elif app_name == "website" and route == "/view/tiltyard/games/":
                                row_heights = page.evaluate(
                                    """() => Array.from(document.querySelectorAll('.ggp-observed-games-table tbody tr'))
                                        .map((tr) => tr.getBoundingClientRect().height)"""
                                )
                                if len(row_heights) < 3:
                                    route_errs.append(f"expected >=3 game rows on mobile games page, got {len(row_heights)}")
                                elif max(row_heights) > 48:
                                    route_errs.append(
                                        f"mobile games rows too tall: max={max(row_heights):.1f}px > 48px"
                                    )
                        elif vp_name == "desktop":
                            if not metrics["isWide"]:
                                route_errs.append("expected inline desktop header (.is-wide)")
                            if app_name == "website" and route == "/":
                                # Verify Docs dropdown opens and stays inside viewport
                                page.click(".ggp-nav-dropdown-trigger")
                                page.wait_for_timeout(80)
                                route_errs.extend(check_box_in_viewport(page, ".ggp-nav-dropdown-list", vw, f"{label} docs dropdown"))
                                page.keyboard.press("Escape")
                                page.wait_for_timeout(40)

                                # Verify '/' shortcut focuses header search without leaking '/'
                                page.click("h1")
                                page.keyboard.press("/")
                                page.wait_for_timeout(80)
                                focused_val = page.evaluate(
                                    """() => {
                                        const el = document.querySelector('.ggp-omni--header .ggp-omni-input');
                                        return { focused: document.activeElement === el, value: el ? el.value : null };
                                    }"""
                                )
                                if not focused_val["focused"] or focused_val["value"] != "":
                                    route_errs.append(f"'/' shortcut bug: {focused_val}")
                                page.keyboard.type("ticTacToe")
                                page.wait_for_timeout(120)
                                route_errs.extend(check_box_in_viewport(page, ".ggp-omni-dropdown--header", vw, f"{label} dropdown"))
                                page.keyboard.press("Escape")
                            elif app_name == "website" and route == "/kiosk/":
                                page.wait_for_timeout(300)
                                iframe_h = page.evaluate(
                                    """() => {
                                        const f = document.querySelector('iframe.ggp-sandbox-iframe');
                                        return f ? f.getBoundingClientRect().height : 0;
                                    }"""
                                )
                                if iframe_h < 400:
                                    route_errs.append(f"desktop kiosk board iframe did not auto-resize (height={iframe_h:.1f}px < 400px)")

                        if route_errs:
                            failures.append(f"[FAIL] {label}\n  - " + "\n  - ".join(route_errs))
                            print(f"  [FAIL] {label}")
                        else:
                            print(f"  [PASS] {label} (header={metrics['headerHeight']:.0f}px, wide={metrics['isWide']})")

                page.close()
            browser.close()
    finally:
        for srv, _ in servers.values():
            srv.shutdown()
            srv.server_close()

    elapsed = time.monotonic() - t0
    print(f"Responsive audit: {total_checks - len(failures)}/{total_checks} checks passed in {elapsed:.1f}s")
    if failures:
        print("\n".join(failures), file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(run_checks())
