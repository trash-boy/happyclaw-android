#!/usr/bin/env python3
"""Run the Jituo acceptance cases on a prepared, foreground Android test session."""
import argparse
import json
import os
import re
import signal
import time
from contextlib import ExitStack
from pathlib import Path

from phone_use import Phone, is_tag, require

PACKAGE = 'io.happyclaw.android'
COCKPIT, COCKPIT_SPLIT, COCKPIT_NARROW = '3280x1920', '2186x1720', '1094x1720'
FULL, SPLIT, NARROW = '2560x1600', '1706x1400', '854x1400'
TABS = ('chat', 'workspaces', 'agents', 'automations', 'platform')


def matches_key(node, key):
    return node.tag == key if is_tag(key) else node.text.strip() == key


def one(nodes, key):
    matches = [n for n in nodes if matches_key(n, key)]
    if len(matches) != 1:
        raise LookupError(key)
    return matches[0]


def has(nodes, key):
    return any(matches_key(n, key) for n in nodes)


def reply_controls(nodes):
    for node in reversed(nodes):
        if node.tag.startswith('reply.read.') and node.text.strip() == '朗读':
            copy = 'reply.copy.' + node.tag.removeprefix('reply.read.')
            if has(nodes, copy) and one(nodes, copy).text.strip() == '复制':
                return node.tag, copy
    return None


def selected(nodes, tab):
    return [t for t in TABS if one(nodes, 'nav.tab.' + t).flag('selected')] == [tab]


def mode_selected(nodes, mode):
    node = one(nodes, 'appearance.mode.' + mode)
    # Compose exposes radio button selection through checked on Android.
    return node.flag('checked' if str(node.attrs.get('checkable')).lower() == 'true' else 'selected')


def display_settings(output, key):
    pattern = r'\d+x\d+' if key == 'size' else r'\d+'
    rows = re.findall(rf'^(Physical|Override) {key}: ({pattern})\s*$', output, re.M)
    values = dict(rows)
    require(len(rows) == len(values) and 'Physical' in values and ('Override' not in output or 'Override' in values),
            f'Unrecognized wm {key} response')
    return values['Physical'], values.get('Override', 'reset')


def display_value(output, key):
    return display_settings(output, key)[1]


def default_display(output):
    """Read only display 0, the display changed by wm without -d."""
    sections = re.split(r'(?m)^\s*Display:\s*mDisplayId=(\d+)\b', output)
    if len(sections) > 1:
        primary = [body for number, body in zip(sections[1::2], sections[2::2]) if number == '0']
        require(len(primary) == 1, 'Missing or ambiguous default display')
        output = primary[0]
    sizes = re.findall(r'\bcur=(\d+x\d+)\b', output)
    require(len(sizes) == 1, 'Missing or ambiguous current display size')
    # DisplayFrames describes the live display, unlike individual window rotations.
    rotations = re.findall(r'\bDisplayFrames\b[^\n]*?\br=(\w+)', output)
    if not rotations:
        rotations = re.findall(r'\b(?:mDisplayRotation|mRotation|rotation)[= ]+(\w+)', output)
    values = {'0': 0, '1': 1, '2': 2, '3': 3,
              'ROTATION_0': 0, 'ROTATION_90': 1, 'ROTATION_180': 2, 'ROTATION_270': 3}
    turns = {values.get(rotation) for rotation in rotations}
    require(len(turns) == 1 and None not in turns, 'Missing or ambiguous display rotation')
    return sizes[0], turns.pop()


def layout(nodes, size, typing=False):
    width, height = map(int, size.split('x'))
    narrow = size in (NARROW, COCKPIT_NARROW)
    if has(nodes, 'chat.settings') == typing or has(nodes, 'chat.appearance') == typing:
        return False
    if narrow:
        if has(nodes, '收起会话列表') or has(nodes, '展开会话列表'):
            return False
    elif not typing:
        if not has(nodes, '收起会话列表') or has(nodes, '展开会话列表'):
            return False
    else:
        # CockpitLayoutPolicy keeps the session pane open when remaining height >= 420dp,
        # and collapses it when remaining height < 420dp. Exactly one toggle state must show.
        if has(nodes, '收起会话列表') == has(nodes, '展开会话列表'):
            return False
    if has(nodes, '收起键盘') != typing:
        return False
    if narrow and typing:
        if any(has(nodes, 'nav.tab.' + t) for t in TABS):
            return False
    else:
        if not selected(nodes, 'chat'):
            return False
        first, last = [one(nodes, 'nav.tab.' + t).bounds() for t in ('chat', 'platform')]
        if not (first[2] <= last[0] if narrow else first[3] <= last[1]):
            return False
    for key in ['composer.input', 'composer.voice', 'composer.action'] + (['收起键盘'] if typing else []):
        x, y, right, bottom = one(nodes, key).bounds()
        if not (0 <= x < right <= width and 0 <= y < bottom <= height and bottom - y >= 36):
            return False
    if size == COCKPIT and not typing and has(nodes, 'chat.timeline'):
        sx, _, sright, _ = one(nodes, 'chat.sidebar').bounds()
        tx, _, tright, _ = one(nodes, 'chat.timeline').bounds()
        dx, _, dright, _ = one(nodes, 'chat.deck').bounds()
        # 1640x960dp @ 320dpi (2px/dp): main stage >= 756dp (1512px), eliminating the 720dp lock.
        if not (0 <= sx < sright <= tx < tright <= dx < dright <= width and tright - tx >= 1500):
            return False
    return True


def briefing_no_red_tts_error(nodes):
    return not any('检查系统语音合成引擎' in n.text for n in nodes)


def briefing_ready(nodes, index=1):
    if not progress(nodes, index) or not briefing_no_red_tts_error(nodes):
        return False
    # Either active cloud/local TTS playback ('暂停') or calm no-TTS silent summary mode ('briefing.silent').
    return has(nodes, '暂停') or (has(nodes, 'briefing.silent') and has(nodes, '播放'))


def countdown(nodes, minutes, paused=False):
    match = re.fullmatch(r'(已暂停|剩余) (\d+):(\d{2})', one(nodes, 'rest.status').text.strip())
    if not match or (match[1] == '已暂停') != paused:
        return False
    seconds = int(match[2]) * 60 + int(match[3])
    return minutes * 60 - 45 <= seconds <= minutes * 60


def progress(nodes, index):
    match = re.fullmatch(r'(\d+) / (\d+)', one(nodes, 'briefing.progress').text.strip())
    return (match and int(match[1]) == index and int(match[2]) >= 2 and
            one(nodes, 'briefing.body').text.strip())


class Suite:
    def __init__(self, phone, out, disposable, updates):
        self.phone, self.out = phone, out
        self.disposable, self.updates = disposable, updates
        self.report = {'status': 'running', 'steps': [], 'cases': {}, 'errors': []}
        self.case = 'setup'
        self.pid = None

    def save(self):
        temp = self.out / 'report.tmp'
        temp.write_text(json.dumps(self.report, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')
        temp.replace(self.out / 'report.json')

    def guard(self, record):
        try:
            pid = self.phone.shell('pidof', PACKAGE)
            record['pid'] = pid
        finally:
            # pidof exits nonzero on process death. Collect crash evidence even then.
            crash = self.phone.shell('logcat', '-b', 'crash', '-d', '-v', 'epoch', '-T', self.start)
            record['crash_lines'] = sum(1 for line in crash.splitlines() if line.strip() and not line.startswith('---------'))
        require(pid.isdigit() and pid == self.pid, 'App died or restarted')
        require(record['crash_lines'] == 0, 'New crash buffer entries (including possible FATAL EXCEPTION)')

    def wait(self, check, label):
        end = time.monotonic() + 14
        while True:
            if label == '复制':
                # The 1.8 s feedback may expire during a hierarchy dump. Apply the
                # same control-specific assertion to the first MCP frame as well.
                quick = self.phone.listing()
                try:
                    if check(quick):
                        return quick
                except LookupError:
                    pass
            nodes = self.phone.tree()
            if label == 'composer.voice' and has(nodes, 'dictation.stop'):
                raise RuntimeError('Unexpected recording, cold-start the test session before TC07')
            if self.case == 'TC04':
                require(not has(nodes, 'shell.reconnect'), 'Unexpected recovery banner')
            try:
                if check(nodes):
                    return nodes
            except LookupError:
                pass
            if time.monotonic() >= end:
                raise TimeoutError(f'UI assertion timed out at {label}')
            time.sleep(.25)

    def step(self, label, action, check):
        record = {'case': self.case, 'step': label, 'errors': []}
        self.report['steps'].append(record)
        name = f"{len(self.report['steps']):03}-{self.case}"
        print(name, label, flush=True)
        try:
            if action:
                action()
            nodes = self.wait(check, label)
        except Exception as exc:
            record['errors'].append(str(exc))
        finally:
            try:
                record['screenshot'] = self.phone.screenshot(self.out / name)
            except Exception as exc:
                record['errors'].append(str(exc))
            try:
                self.guard(record)
            except Exception as exc:
                record['errors'].append(str(exc))
            self.save()
        require(not record['errors'], f'{label} failed: ' + ', '.join(record['errors']))
        return nodes

    def tap(self, key, check):
        return self.step(key, lambda: self.phone.tap(key), check)

    def tab(self, tab):
        return self.tap('nav.tab.' + tab, lambda n: selected(n, tab) and has(n, 'nav.page.' + tab))

    def wm(self, key, value):
        self.phone.shell('wm', key, value)
        physical, override = display_settings(self.phone.shell('wm', key), key)
        # Android omits an override that equals the physical panel setting.
        require(override == value or (override == 'reset' and physical == value),
                f'wm {key} did not apply')

    def resize(self, size):
        def display():
            return default_display(self.phone.shell('dumpsys', 'window', 'displays'))

        def change():
            _, rotation = display()
            # wm uses the physical panel's rotation-0 axes, even for portrait splits.
            base = 'x'.join(reversed(size.split('x'))) if rotation in (1, 3) else size
            self.wm('density', '320')
            self.wm('size', base)
            # WindowManager may still report the previous configuration briefly.
            deadline = time.monotonic() + 5
            while True:
                current, actual_rotation = display()
                if current == size:
                    return
                require(time.monotonic() < deadline,
                        f'Expected cur={size}, got cur={current} (rotation={actual_rotation}, wm size {base})')
                time.sleep(.25)
        self.step(size, change, lambda n: layout(n, size))

    def tc01(self):
        self.resize(COCKPIT)
        if has(self.phone.tree(), 'chat.deck.toggle'):
            self.tap('chat.deck.toggle', lambda n: not has(n, 'chat.deck') and has(n, 'chat.timeline'))
            self.tap('chat.deck.toggle', lambda n: has(n, 'chat.deck') and layout(n, COCKPIT))
        for size in (COCKPIT_SPLIT, COCKPIT_NARROW, FULL, SPLIT, NARROW):
            self.resize(size)
        self.step('reset viewport', lambda: (self.wm('size', 'reset'), self.wm('density', 'reset')),
                  lambda n: has(n, 'composer.input'))

    def above_keyboard(self, nodes, size):
        if not layout(nodes, size, True) or 'mInputShown=true' not in self.phone.shell('dumpsys', 'input_method'):
            return False
        # InsetsSource on Android 13+ includes the actual IME frame, even on split screens.
        display = self.phone.shell('dumpsys', 'window', 'displays')
        frame = re.search(r'(?:type=ime|ITYPE_IME).*?frame=\[\d+,(\d+)\]\[\d+,(\d+)\].*?visible=true', display, re.I)
        if not frame or int(frame[1]) >= int(frame[2]):
            return False
        return all(one(nodes, key).bounds()[3] <= int(frame[1]) for key in
                   ('composer.input', 'composer.voice', 'composer.action', '收起键盘'))

    def tc02(self):
        for size in (FULL, NARROW):
            self.resize(size)
            self.tap('composer.input', lambda n: self.above_keyboard(n, size))
            self.tap('收起键盘', lambda n: layout(n, size) and
                     'mInputShown=false' in self.phone.shell('dumpsys', 'input_method'))
        self.resize(FULL)

    def tc03(self):
        self.tap('收起会话列表', lambda n: has(n, '展开会话列表') and not has(n, '收起会话列表'))
        expanded = self.tap('展开会话列表', lambda n: layout(n, FULL) and reply_controls(n))
        read, copy = reply_controls(expanded)
        self.step('朗读', lambda: self.phone.tap(read), lambda n: one(n, read).text.strip() == '停止朗读')
        self.step('停止朗读', lambda: self.phone.tap(read), lambda n: one(n, read).text.strip() == '朗读' and
                  not has(n, '停止朗读') and one(n, copy).text.strip() == '复制')
        self.step('复制', lambda: self.phone.tap(copy), lambda n: one(n, copy).text.strip() == '已复制')
        self.tap('会话检查器', lambda n: has(n, 'inspector.close') and has(n, '会话检查器'))
        self.tap('inspector.close', lambda n: has(n, 'composer.input') and not has(n, 'inspector.close'))

    def shortcut(self, name):
        title = {'appearance': '外观与主题', 'settings': '账号与服务器设置'}[name]
        return self.tap('chat.' + name, lambda n: has(n, title) and selected(n, 'chat'))

    def back(self):
        return self.tap('返回', lambda n: selected(n, 'chat') and has(n, 'composer.input'))

    def tc04(self):
        for name in ('appearance', 'settings'):
            self.shortcut(name)
            self.back()
            self.tab('platform')
            self.tab('chat')
            self.step('connection grace period', lambda: time.sleep(2.6), lambda n: has(n, 'composer.input'))

    def tc05(self):
        self.tab('platform')
        opened = self.tap('briefing.open', lambda n: briefing_ready(n, 1))
        silent = has(opened, 'briefing.silent')
        if not silent:
            self.tap('briefing.play', lambda n: progress(n, 1) and has(n, '播放') and briefing_no_red_tts_error(n))
        first = self.tap('briefing.rate', lambda n: has(n, '语速 1.25x') and briefing_no_red_tts_error(n))
        body = one(first, 'briefing.body').text
        if has(first, 'briefing.queue.1'):
            self.tap('briefing.queue.1', lambda n: progress(n, 2) and one(n, 'briefing.body').text != body)
            self.tap('briefing.queue.0', lambda n: progress(n, 1) and one(n, 'briefing.body').text == body)
        self.tap('briefing.next', lambda n: progress(n, 2) and one(n, 'briefing.body').text != body)
        self.tap('briefing.previous', lambda n: progress(n, 1) and one(n, 'briefing.body').text == body)
        self.tap('briefing.play', lambda n: (has(n, 'briefing.silent') if silent else has(n, '暂停')) and
                 briefing_no_red_tts_error(n))
        self.tap('briefing.back', lambda n: has(n, 'briefing.open') and not has(n, 'briefing.body'))

    def tc06(self):
        self.tap('rest.open', lambda n: has(n, 'rest.screen') and has(n, '恢复原亮度') and not has(n, 'nav.tab.chat'))
        for tag, minutes in [('charge', 10), ('nap', 20), ('lunch', 30), ('extend', 35)]:
            self.tap('rest.' + tag, lambda n: countdown(n, minutes))
        self.tap('rest.pause', lambda n: countdown(n, 35, True) and has(n, '继续'))
        self.tap('rest.brightness', lambda n: has(n, '调暗屏幕') and not has(n, '恢复原亮度'))
        self.tap('rest.exit', lambda n: has(n, 'rest.open') and not has(n, 'rest.screen'))
        self.tab('chat')

    def scroll_to(self, key, down=True):
        # Scroll only the centered settings pane. All clicks use fresh MCP elements.
        for _ in range(5):
            nodes = self.phone.tree()
            if has(nodes, key):
                return nodes
            y1, y2 = (1200, 480) if down else (480, 1200)
            self.step('scroll to ' + key, lambda: self.phone.shell('input', 'swipe', '1280', str(y1), '1280', str(y2), '400'),
                      lambda n: selected(n, 'chat'))
        return self.wait(lambda n: has(n, key), key)

    def switch(self, key, value):
        if one(self.scroll_to(key), key).flag('checked') != value:
            self.tap(key, lambda n: one(n, key).flag('checked') == value)

    def restore_voice(self, original):
        nodes = self.phone.tree()
        if has(nodes, 'dictation.cancel'):
            nodes = self.tap('dictation.cancel', lambda n: has(n, 'composer.input'))
        if has(nodes, 'chat.settings'):
            self.shortcut('settings')
        self.switch('settings.preferBuiltIn', original)
        self.scroll_to('返回', False)
        self.back()

    def tc07(self):
        key = 'settings.preferBuiltIn'
        self.shortcut('settings')
        original = one(self.scroll_to(key), key).flag('checked')
        self.report['preferBuiltIn'] = original
        try:
            self.switch(key, not original)
            self.switch(key, True)
            self.scroll_to('返回', False)
            self.back()
            self.tap('composer.voice', lambda n: has(n, 'dictation.confirm') and has(n, 'dictation.cancel') and
                     any('60 秒' in i.text and '45 秒' in i.text for i in n))
            self.tap('dictation.cancel', lambda n: has(n, 'composer.input') and not has(n, 'dictation.confirm'))
        finally:
            self.restore_voice(original)
        require(self.disposable, 'TC07 requires --disposable-pending and one synthetic queue entry')
        self.step('one disposable pending item', None, lambda n: has(n, '有 1 条离线语音待转写') and
                  one(n, 'pending_dictation.retry').flag('enabled') and one(n, 'pending_dictation.clear').flag('enabled'))
        def clear_prompt(nodes):
            return (has(nodes, '清除 1 条暂存语音？') and has(nodes, 'pending_dictation.clear.cancel') and
                    has(nodes, 'pending_dictation.clear.confirm'))

        self.tap('pending_dictation.clear', clear_prompt)
        self.tap('pending_dictation.clear.cancel', lambda n: has(n, '有 1 条离线语音待转写') and
                 has(n, 'pending_dictation.clear') and not has(n, 'pending_dictation.clear.confirm'))
        self.tap('pending_dictation.clear', clear_prompt)
        self.tap('pending_dictation.clear.confirm', lambda n: not has(n, 'pending_dictation.retry') and
                 not has(n, 'pending_dictation.clear') and has(n, 'composer.input'))

    def tc08(self):
        nodes = self.shortcut('appearance')
        key = 'appearance.autoNight'
        original = one(nodes, key).flag('checked')
        mode, = [m for m in ('system', 'light', 'dark') if mode_selected(nodes, m)]
        self.report.update(autoNight=original, mode=mode)
        with ExitStack() as restore:
            restore.callback(self.switch, key, original)
            restore.callback(self.mode, mode)
            self.switch(key, False)
            self.mode('light')
            self.step('light baseline', None, lambda n: has(n, 'appearance.preview.light'))
            self.switch(key, True)
            clock = self.phone.shell('date', '+%H%M')
            require(re.fullmatch(r'\d{4}', clock), 'Missing device clock')
            night = clock >= '1830' or clock < '0630'
            self.report['localTime'] = clock
            self.step('automatic appearance', None, lambda n: has(n, 'appearance.preview.' + ('dark' if night else 'light')))
            self.switch(key, False)
            self.step('restore light', None, lambda n: has(n, 'appearance.preview.light'))
        self.back()
        self.shortcut('settings')
        package = self.phone.shell('dumpsys', 'package', PACKAGE)
        version = re.search(r'\bversionName=(\S+)', package)
        code = re.search(r'\bversionCode=(\d+)\b', package)
        require(version and code, 'Cannot determine installed version')
        self.report['version'] = version[1]
        self.report['versionCode'] = int(code[1])
        expected = f'{version[1]} ({code[1]})'
        self.scroll_to('settings.version')
        self.scroll_to('jituo_update_check' if self.updates else 'jituo_update_unconfigured')
        self.step('version and update channel', None, lambda n: one(n, 'settings.version').text.strip() == expected and
                  has(n, 'jituo_update_check') == self.updates and has(n, '检查更新') == self.updates and
                  has(n, 'jituo_update_unconfigured') == (not self.updates) and
                  has(n, '本地构建未配置更新源') == (not self.updates))
        self.scroll_to('返回', False)
        self.back()

    def mode(self, mode):
        key = 'appearance.mode.' + mode
        if not mode_selected(self.phone.tree(), mode):
            self.tap(key, lambda n: mode_selected(n, mode))

    def tc09(self):
        for tab in (*TABS[1:], 'chat'):
            self.tab(tab)

    def cleanup(self):
        self.case = 'cleanup'
        try:
            nodes = self.phone.tree()
            for key in ('dictation.cancel', 'rest.exit', 'briefing.back', 'inspector.close'):
                if has(nodes, key):
                    nodes = self.tap(key, lambda n: not has(n, key))
            if has(nodes, 'nav.tab.chat'):
                if not selected(nodes, 'chat'):
                    nodes = self.tab('chat')
                elif not has(nodes, 'nav.page.chat') and not has(nodes, 'composer.input'):
                    if not has(nodes, '返回'):
                        self.scroll_to('返回', False)
                    nodes = self.back()
            active = next((n.tag for n in nodes if n.tag.startswith('reply.read.') and n.text.strip() == '停止朗读'), None)
            if active:
                nodes = self.step('停止朗读', lambda: self.phone.tap(active),
                                  lambda n: one(n, active).text.strip() == '朗读')
            for key in ('收起键盘', '展开会话列表'):
                if has(nodes, key):
                    nodes = self.tap(key, lambda n: not has(n, key))
        except (Exception, KeyboardInterrupt) as exc:
            self.report['errors'].append(f'overlay cleanup: {type(exc).__name__} {exc}')
        for key, original in self.report.get('display', {}).items():
            try:
                self.wm(key, original)
            except (Exception, KeyboardInterrupt) as exc:
                self.report['errors'].append(f'restore {key}: {type(exc).__name__} {exc}')
        if self.pid:
            try:
                self.step('restored display', None, lambda n: has(n, 'nav.tab.chat'))
            except Exception as exc:
                self.report['errors'].append(str(exc))

    def run(self):
        try:
            self.start = self.phone.shell('date', '+%s.%3N')
            require(re.fullmatch(r'\d+\.\d{3}', self.start), 'Cannot set device crash log baseline')
            self.pid = self.phone.shell('pidof', PACKAGE)
            require(self.pid.isdigit(), 'Start the test session before running')
            self.step('foreground chat', None, lambda n: selected(n, 'chat') and has(n, 'composer.voice'))
            physical, original = display_settings(self.phone.shell('wm', 'size'), 'size')
            self.report['physicalSize'] = physical
            self.report['display'] = {'size': original, 'density': display_value(self.phone.shell('wm', 'density'), 'density')}
            self.save()
            for i in range(1, 10):
                self.case = f'TC{i:02}'
                self.report['cases'][self.case] = 'failed'
                getattr(self, self.case.lower())()
                self.report['cases'][self.case] = 'passed'
        except (Exception, KeyboardInterrupt) as exc:
            self.report['errors'].append(f'{self.case}: {type(exc).__name__} {exc}')
        finally:
            if 'display' in self.report:
                self.cleanup()
            self.report['status'] = 'failed' if self.report['errors'] else 'passed'
            self.save()
        return self.report['status'] == 'passed'


def interrupt(*_):
    raise KeyboardInterrupt


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--device', required=True, help='android:<hardware-serial> or android:<ip>:<port>')
    parser.add_argument('--output', type=Path, required=True, help='new private directory')
    parser.add_argument('--disposable-pending', action='store_true', help='allow clearing the single synthetic pending recording')
    parser.add_argument('--updates', choices=['enabled', 'disabled'], default='enabled')
    args = parser.parse_args()
    if not re.fullmatch(r'android:[\w.:-]+', args.device):
        parser.error('Expected android:<serial>')
    os.umask(0o077)
    args.output.mkdir(parents=True, exist_ok=False)
    signal.signal(signal.SIGTERM, interrupt)
    suite = Suite(Phone(args.device.split(':', 1)[1]), args.output, args.disposable_pending, args.updates == 'enabled')
    try:
        with suite.phone:
            passed = suite.run()
    except (Exception, KeyboardInterrupt) as exc:
        suite.report['errors'].append(f'{type(exc).__name__} {exc}')
        suite.report['status'] = 'failed'
        suite.save()
        passed = False
    print(suite.report['status'], args.output / 'report.json', *suite.report['errors'], sep='\n')
    return 0 if passed else 1


if __name__ == '__main__':
    raise SystemExit(main())
