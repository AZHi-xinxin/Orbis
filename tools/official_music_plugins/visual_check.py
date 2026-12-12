#!/usr/bin/env python3
"""Offline HTML layout smoke. Blocks all browser requests, does not invoke host functions."""
import argparse
import json
from pathlib import Path
from playwright.sync_api import sync_playwright


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("directory", type=Path)
    args = parser.parse_args()
    rows = []
    with sync_playwright() as p:
        browser = p.chromium.launch(headless=True)
        try:
            for kind in ("suno_music", "kits_voice"):
                body = json.loads((args.directory / ("orbis_" + kind + ".orbis-plugin.json")).read_text())["manifest"]
                for width in (320, 412):
                    page = browser.new_page(viewport={"width": width, "height": 900}, device_scale_factor=1)
                    failures, requests = [], []
                    page.on("pageerror", lambda e: failures.append(str(e)))
                    def abort(route):
                        requests.append(route.request.url)
                        route.abort()
                    page.route("**/*", abort)
                    page.set_content(body["pageHtml"], wait_until="domcontentloaded")
                    stats = page.evaluate("""() => ({viewport:innerWidth, width:document.documentElement.scrollWidth,
                      buttons:[...document.querySelectorAll('button')].map(e=>({label:e.textContent,w:e.getBoundingClientRect().width,h:e.getBoundingClientRect().height})),
                      inputs:[...document.querySelectorAll('input,textarea,select')].map(e=>({right:e.getBoundingClientRect().right,left:e.getBoundingClientRect().left}))})""")
                    assert stats["width"] <= width, stats
                    assert all(x["h"] >= 40 for x in stats["buttons"]), stats
                    assert all(x["right"] <= width and x["left"] >= 0 for x in stats["inputs"]), stats
                    assert not failures, failures
                    assert not requests, requests
                    screenshot = args.directory / ("preview-" + kind + "-" + str(width) + ".png")
                    page.screenshot(path=str(screenshot), full_page=True)
                    rows.append({"plugin":body["name"], "width":width, "horizontal_overflow":False,
                                 "page_errors":failures,"network_requests":requests,"screenshot":screenshot.name})
                    page.close()
        finally:
            browser.close()
    (args.directory / "offline-visual-check.json").write_text(json.dumps(rows, ensure_ascii=False, indent=2) + "\n")
    print(json.dumps(rows, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
