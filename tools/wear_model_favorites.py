#!/usr/bin/env python3
"""Exercise favorite persistence and selection on a fresh disposable P1 round AVD."""
import argparse
from pathlib import Path
import re
import time
import xml.etree.ElementTree as ET

from wear_adb import PACKAGE, adb_call, adb_path, discover_watch, require_debug, screenshot


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--screenshots', type=Path, required=True)
    args = parser.parse_args()
    serial, _ = discover_watch(adb_call, required_name='WristPrompt_P1_Round')

    def device(*parts):
        return adb_call('-s', serial, *parts)

    require_debug(device)
    if '454x454' not in device('shell', 'wm', 'size'):
        raise RuntimeError('Expected the disposable 454x454 round display')

    def rows():
        device('shell', 'uiautomator', 'dump', '/sdcard/p1-favorites.xml')
        root = ET.fromstring(device('shell', 'cat', '/sdcard/p1-favorites.xml'))
        # Compose exposes the label as a child of the actionable node.
        for control in root.iter('node'):
            if control.get('clickable') != 'true':
                continue
            for node in control.iter('node'):
                label = node.get('text', '')
                if label.startswith(('★ Synthetic model ', '☆ Synthetic model ', '✓ Synthetic model ')):
                    assert control.get('checkable') == 'true', label
                    expected = 'false' if label.startswith('☆') else 'true'
                    assert control.get('checked') == expected, label
        return {node.get('text'): node.get('bounds') for node in root.iter('node') if node.get('text')}

    def wait_for(*labels):
        deadline = time.monotonic() + 25
        while time.monotonic() < deadline:
            visible = rows()
            if all(label in visible for label in labels):
                return visible
        raise RuntimeError('Expected favorites UI labels were not visible: ' + ', '.join(labels))

    def tap(label):
        for _ in range(6):
            visible = rows()
            if label in visible:
                left, top, right, bottom = map(int, re.findall(r'\d+', visible[label]))
                x, y = (left + right) // 2, (top + bottom) // 2
                if 65 <= y <= 395:
                    device('shell', 'input', 'tap', str(x), str(y))
                    return
                direction = 1 if y < 65 else -1
            else:
                direction = -1
            device('shell', 'input', 'swipe', '227', '227', '227', str(227 + direction * 145), '450')
        raise RuntimeError('Could not reach ' + label)

    def restart():
        device('shell', 'am', 'force-stop', PACKAGE)
        device('shell', 'am', 'start', '-W', '-n', PACKAGE + '/.favorites.DebugModelFavoritesActivity', '-f', '0x10008000')
        wait_for('Manage favorites', '✓ Synthetic model 1')

    def ordered(first, second):
        visible = wait_for(first, second)
        assert list(visible).index(first) < list(visible).index(second), visible

    def capture(name):
        screenshot(adb_path(), serial, args.screenshots / name)

    saved_font = device('shell', 'settings', 'get', 'system', 'font_scale')
    try:
        device('shell', 'settings', 'put', 'system', 'font_scale', '1.0')
        restart()
        ordered('✓ Synthetic model 1', 'Synthetic model 2')
        tap('Manage favorites')
        tap('☆ Synthetic model 2')
        wait_for('★ Synthetic model 2')
        capture('normal-manage.png')
        tap('Done')
        ordered('Synthetic model 2', '✓ Synthetic model 1')
        capture('normal-favorite.png')
        device('shell', 'settings', 'put', 'system', 'font_scale', '1.3')
        restart()
        ordered('Synthetic model 2', '✓ Synthetic model 1')
        capture('enlarged-restored.png')
        # On the round enlarged display the mode control can be above the initial viewport.
        device('shell', 'input', 'swipe', '227', '150', '227', '280', '450')
        tap('Manage favorites')
        tap('★ Synthetic model 2')
        wait_for('☆ Synthetic model 2')
        capture('enlarged-unfavorited.png')
        restart()
        ordered('✓ Synthetic model 1', 'Synthetic model 2')
        capture('enlarged-removal-restored.png')
        print('PASS — favorites add/remove, priority, unchanged selection, persistence, 1.0 and 1.3 font scales')
    finally:
        device('shell', 'settings', 'put', 'system', 'font_scale', saved_font)


if __name__ == '__main__':
    main()
