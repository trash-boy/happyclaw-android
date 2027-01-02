"""Offline regression tests. These doubles never spawn adb or phone-use."""
import base64
import io
import json
import tempfile
import unittest
from pathlib import Path
from unittest.mock import Mock, patch

from jituo_phone_use_e2e import (COCKPIT, COCKPIT_SPLIT, COCKPIT_NARROW, FULL, SPLIT, NARROW,
                                TABS, Suite, briefing_ready, countdown, default_display, display_value,
                                layout, matches_key, mode_selected, progress, selected)
from phone_use import Node, Phone, elements, is_tag, selection_confirmed


def node(tag, text='', **attrs):
    attrs.setdefault('bounds', [32, 100, 190, 190])
    return Node(tag, text, 0, attrs)


def tabs(active='chat', narrow=False):
    result = [node('nav.page.' + active)]
    for index, tab in enumerate(TABS):
        x, y = (index * 140, 1250) if narrow else (10, index * 180)
        result.append(node('nav.tab.' + tab, selected=active == tab, bounds=[x, y, x + 120, y + 120]))
    return result


def chat(size, ime=False):
    narrow = size in (NARROW, COCKPIT_NARROW)
    nodes = [] if narrow and ime else tabs(narrow=narrow)
    nodes += [node('composer.' + tag) for tag in ('input', 'voice', 'action')]
    if ime:
        nodes.append(node('', '收起键盘'))
    else:
        nodes += [node('chat.appearance'), node('chat.settings')]
    if not narrow:
        nodes.append(node('', '展开会话列表' if ime else '收起会话列表'))
    return nodes


class ProtocolTest(unittest.TestCase):
    def setUp(self):
        run = patch('phone_use.subprocess.run')
        self.run_adb = run.start()
        self.addCleanup(run.stop)
        self.transports = {'fixture': 'fixture'}

        def response(command, **kwargs):
            if command == ['adb', 'devices']:
                lines = [f'{serial}\tdevice' for serial in self.transports]
                return Mock(stdout='List of devices attached\n' + '\n'.join(lines))
            serial = command[2]
            self.assertEqual(['adb', '-s', serial, 'shell'], command[:4])
            if command[4:] == ['getprop', 'ro.serialno']:
                return Mock(stdout=self.transports[serial] + '\n')
            self.assertEqual(['pidof', 'test'], command[4:])
            return Mock(stdout='42')

        self.run_adb.side_effect = response

    def local_phone(self, selection, *responses, requested='fixture'):
        # Mirror the local tools/list contract, including tools with no properties.
        schemas = {'phone_select_device': ['device'], 'phone_list_elements': ['limit', 'filter'],
                   'phone_tap_element': ['text', 'match', 'index', 'id'], 'phone_screenshot': ['x', 'y', 'width', 'height']}
        tools = [{'name': name, 'inputSchema': {'properties': {k: {} for k in fields},
                  'required': {'phone_select_device': ['device'], 'phone_tap_element': ['text']}.get(name, []),
                  'additionalProperties': False}} for name, fields in schemas.items()]
        tools.append({'name': 'phone_status', 'inputSchema': {'type': 'object'}})
        phone = Phone(requested)
        if requested == 'fixture':
            phone.shell = Mock(side_effect=AssertionError('Unexpected shell call'))
        phone.rpc = Mock(side_effect=[{}, None, {'tools': tools}, selection, *responses])
        with patch('phone_use.subprocess.Popen') as spawn:
            phone.__enter__()
            self.assertEqual(phone.adb_serial, spawn.call_args.kwargs['env']['ANDROID_SERIAL'])
        self.addCleanup(phone.close)
        return phone

    def test_wifi_and_usb_bind_mcp_and_shell_to_one_device(self):
        hardware, endpoint = '613afbe5', '192.168.0.109:35463'
        mdns = 'adb-613afbe5-abc._adb-tls-connect._tcp.'
        for requested, transport, confirmed in (
            (hardware, hardware, hardware), (hardware, endpoint, hardware), (hardware, mdns, hardware),
            (endpoint, endpoint, hardware), (endpoint, endpoint, endpoint), (mdns, mdns, hardware),
        ):
            with self.subTest(requested=requested, transport=transport, confirmed=confirmed):
                self.transports = {'other': 'other', transport: hardware}
                reply = {'content': [{'type': 'text', 'text': f'已经在控制 24018RPACC (android, android:{confirmed})'}]}
                phone = self.local_phone(reply, {}, requested=requested)
                self.assertEqual(transport, phone.adb_serial)
                self.assertEqual('android:613afbe5', phone.mcp_device_id)
                phone.call('phone_screenshot')
                self.assertEqual({'name': 'phone_select_device', 'arguments': {'device': 'android:613afbe5'}},
                                 phone.rpc.call_args_list[-2].args[1])
                self.assertEqual('42', phone.shell('pidof', 'test'))
                self.assertEqual(['adb', '-s', transport, 'shell', 'pidof', 'test'], self.run_adb.call_args.args[0])

    def test_wifi_rejects_ambiguous_missing_or_invalid_binding_before_mcp(self):
        hardware, endpoint = '613afbe5', '192.168.0.109:35463'
        for requested, devices in (
            (hardware, {endpoint: hardware + '2'}), (hardware, {hardware: 'wrong'}),
            (endpoint, {'192.168.0.109:35464': hardware}), (hardware, {}),
            (endpoint, {endpoint: ''}), (endpoint, {endpoint: 'unknown'}),
            (endpoint, {endpoint: 'other\n613afbe5'}),
            (endpoint, {hardware: hardware, endpoint: hardware}),
            (endpoint, {hardware: 'wrong', endpoint: hardware}),
            (hardware, {endpoint: hardware, '192.168.0.110:34567': hardware}),
        ):
            with self.subTest(requested=requested, devices=devices), patch('phone_use.subprocess.Popen') as spawn:
                self.transports = devices
                with self.assertRaises(RuntimeError):
                    Phone(requested).__enter__()
                spawn.assert_not_called()
        for state in ('offline', 'unauthorized'):
            self.run_adb.side_effect = [Mock(stdout=f'{endpoint}\t{state}\n')]
            with patch('phone_use.subprocess.Popen') as spawn, self.assertRaisesRegex(RuntimeError, 'offline'):
                Phone(endpoint).__enter__()
            spawn.assert_not_called()

    def test_wifi_confirmation_checks_every_id_and_blocks_followup_calls(self):
        endpoint = '192.168.0.109:35463'
        self.transports = {endpoint: '613afbe5'}
        verified = {'ok': True, 'deviceId': 'android:613afbe5', 'serial': endpoint}
        phone = self.local_phone({'structuredContent': verified}, {}, requested=endpoint)
        phone.call('phone_screenshot')
        self.assertTrue(phone.selected)
        for reply in (
            {'structuredContent': dict(verified, serial='other')},
            {'structuredContent': dict(verified, deviceId='android:other')},
            {'structuredContent': verified, 'content': [{'type': 'text', 'text': '已切换到 android:other'}]},
            {'content': [{'type': 'text', 'text': '已经在控制 Pad (android, android:613afbe52)'}]},
            {'content': [{'type': 'text', 'text': f'已切换到 android:{endpoint} (android:613afbe5)'}]},
        ):
            with self.subTest(reply=reply):
                phone = self.local_phone(reply, requested=endpoint)
                with self.assertRaisesRegex(RuntimeError, 'confirm'):
                    phone.listing()
                with self.assertRaisesRegex(RuntimeError, 'previously failed'):
                    phone.call('phone_screenshot')
                self.assertEqual('phone_select_device', phone.rpc.call_args.args[1]['name'])

    def test_local_device_selected_once_and_identifier_is_not_a_row_index(self):
        phone = self.local_phone({'content': [{'type': 'text', 'text': '已切换到平板 (android:fixture)'}]},
            {'structuredContent': {'elements': [{'id': 'composer.voice', 'label': '语音输入', 'index': 87}]}}, {},
            {'content': [{'type': 'text', 'text': 'Button "关闭提示"\nButton "关闭提示" id="inspector.close"'}]}, {},
            {'content': []})
        phone.tap('composer.voice')
        phone.tap('inspector.close')
        phone.call('phone_screenshot')
        self.assertEqual([
            {'name': 'phone_select_device', 'arguments': {'device': 'android:fixture'}},
            {'name': 'phone_list_elements', 'arguments': {'limit': 1000}},
            {'name': 'phone_tap_element', 'arguments': {'text': '', 'id': 'composer.voice'}},
            {'name': 'phone_list_elements', 'arguments': {'limit': 1000}},
            {'name': 'phone_tap_element', 'arguments': {'text': '', 'id': 'inspector.close'}},
            {'name': 'phone_screenshot', 'arguments': {}},
        ], [call.args[1] for call in phone.rpc.call_args_list if call.args[0] == 'tools/call'])

    def test_local_device_missing_mismatched_or_ambiguous_blocks_all_ui_calls(self):
        for reply in ({}, {'structuredContent': {'device': 'android:fixture2'}},
                      {'structuredContent': {'success': False, 'device': 'android:fixture'}},
                      {'content': [{'text': 'android:fixture android:other'}]}):
            phone = self.local_phone(reply)
            with self.assertRaisesRegex(RuntimeError, 'confirm'):
                phone.listing()
            self.assertEqual('phone_select_device', phone.rpc.call_args.args[1]['name'])
            phone.shell.assert_not_called()

    def test_selection_accepts_device_metadata_and_model_os_confirmation(self):
        target = 'android:fixture'
        for reply in (
            {'content': [{'type': 'text', 'text': '已切换到 Xiaomi Pad 6S Pro (24018RPACC Android 15, android:fixture)'}]},
            {'content': [{'type': 'text', 'text': '已切换到 Xiaomi Pad 6S Pro(24018RPACC Android 15,android:fixture)'}]},
            {'content': [{'type': 'text', 'text': '已切换到 Xiaomi Pad 6S Pro（Android 15，android:fixture）'}]},
            {'content': [{'type': 'text', 'text': '已切换到 Derrors 的 Pad (Pad11,1 Android 15, android:fixture)'}]},
            {'content': [{'type': 'text', 'text': '已切换到 android:fixture'}]},
            {'structuredContent': {'ok': True, 'device': target, 'name': 'Xiaomi Pad 6S Pro',
                                   'model': '24018RPACC', 'platform': 'android'}},
            {'structuredContent': {'selected': True, 'deviceId': target, 'name': 'Xiaomi Pad 6S Pro',
                                   'model': '24018RPACC', 'platform': 'android'},
             'content': [{'type': 'text', 'text': 'Switched to Xiaomi Pad 6S Pro (android:fixture)'}]},
            {'structuredContent': {'success': True, 'device_id': target, 'name': 'Xiaomi Pad 6S Pro', 'os': 'Android 15'},
             'content': [{'type': 'text', 'text': '已切换到 Xiaomi Pad 6S Pro (24018RPACC Android 15, android:fixture)'}]},
            {'structuredContent': {'delivery': 'not_sent', 'operationId': 'op-1', 'trace': {'traceId': 'op-1'}},
             'content': [{'type': 'text', 'text': '已经在控制 24018RPACC (android, android:fixture),之后固定控制这台'}]},
        ):
            with self.subTest(reply=reply):
                self.assertTrue(selection_confirmed(reply, target))
                phone = self.local_phone(reply, {'content': []})
                phone.call('phone_screenshot')
                self.assertTrue(phone.selected)

    def test_rejected_selection_blocks_tap_and_evidence_over_stdio(self):
        target = 'android:fixture'
        for result in [
            {'content': [{'type': 'text', 'text': text}]} for text in (
                '切换失败，未找到设备 android:fixture', 'android:fixture', '正在切换到 android:fixture',
                '已切换到 android:fixture2', '已切换到平板 (android:fixture)\n设备离线',
                '已切换到 android:other (android:fixture)', '已切换到平板 (设备离线, android:fixture)',
                '已切换到平板 (android:other, android:fixture)', '已切换到 (Android 15, android:fixture)',
            )
        ] + [
            {'structuredContent': {'device': target}},
            {'structuredContent': {'deviceId': target}},
            {'structuredContent': {'success': True}},
            {'structuredContent': {'error': 'device offline', 'device': target}},
            {'structuredContent': {'success': True, 'device': target, 'error': 'offline'}},
            {'structuredContent': {'deviceId': target, 'selected': False}},
            {'structuredContent': {'device': target, 'status': 'pending'}},
            {'structuredContent': {'ok': True, 'device': target, 'platform': 'ios'}},
            {'structuredContent': {'ok': True, 'device': target},
             'content': [{'type': 'text', 'text': 'Switched to android:fixture\n设备离线'}]},
            {'structuredContent': {'ok': True, 'device': target},
             'content': [{'type': 'text', 'text': 'Switched to android:fixture and android:other'}]},
            {'structuredContent': {'ok': True, 'device': target},
             'content': [{'type': 'text', 'text': '切换失败 android:fixture'}]},
            {'structuredContent': {'device': target}, 'content': [{'type': 'text', 'text': '切换失败'}]},
            {'isError': True, 'content': [{'type': 'text', 'text': '已切换到 android:fixture'}]},
        ]:
            with self.subTest(result=result):
                phone = Phone('fixture')
                phone.proc = Mock(stdin=io.BytesIO())
                phone.schemas = {'phone_list_elements': {}, 'phone_tap_element': {'text': {}, 'id': {}},
                                 'phone_screenshot': {}}
                replies = [result, {'structuredContent': {'elements': [{'id': 'pending_dictation.clear'}]}},
                           {'structuredContent': {'tapped': True}}]
                phone.buffer = b''.join((json.dumps({'jsonrpc': '2.0', 'id': i, 'result': reply}) + '\n').encode()
                                        for i, reply in enumerate(replies, 1))
                with patch.object(phone, 'shell', side_effect=AssertionError('Unexpected shell call')):
                    with self.assertRaises(RuntimeError):
                        phone.tap('pending_dictation.clear')
                    with self.assertRaises(RuntimeError):
                        phone.call('phone_screenshot')
                self.assertFalse(phone.selected)
                self.assertEqual(['phone_select_device'], [json.loads(line)['params']['name']
                                 for line in phone.proc.stdin.getvalue().splitlines()])

    def test_compact_listing_preserves_qualified_ids_and_only_taps_exact_labels(self):
        rows = {'content': [{'type': 'text', 'text': '\n'.join((
            '1. Text "请点击 朗读，或选择 复制。"', '2. Text 朗读，复制',
            '3. Button "朗读"', '4. Button "朗读"', '5. Button "复制" id="pkg:id/reply.copy.last"',
        ))}]}
        phone = self.local_phone({'structuredContent': {'success': True, 'device_id': 'android:fixture'}},
                                 rows, {}, rows, {}, rows, {})
        phone.tap('朗读')
        self.assertEqual({'text': '朗读', 'match': 'exact', 'index': 1}, phone.rpc.call_args.args[1]['arguments'])
        phone.tap('复制')
        self.assertEqual({'text': '复制', 'match': 'exact'}, phone.rpc.call_args.args[1]['arguments'])
        phone.tap('reply.copy.last')
        self.assertEqual({'text': '', 'id': 'pkg:id/reply.copy.last'}, phone.rpc.call_args.args[1]['arguments'])
        phone.shell.assert_not_called()

    def test_scoped_resource_id_keeps_its_package_prefix(self):
        phone = Phone('fixture')
        phone.schemas = {'phone_tap_element': {'device': {}, 'resource_id': {}}}
        phone.listing = Mock(return_value=elements('Button id="pkg:id/composer.voice"'))
        phone.rpc = Mock(return_value={})
        phone.tap('composer.voice')
        phone.rpc.assert_called_once_with('tools/call', {'name': 'phone_tap_element', 'arguments': {
            'device': 'android:fixture', 'resource_id': 'pkg:id/composer.voice'}})

    def test_local_text_index_is_relative_and_duplicate_dismiss_is_rejected(self):
        rows = {'structuredContent': {'elements': [
            {'label': '朗读', 'index': 8}, {'label': '停止朗读'}, {'label': '朗读', 'index': 20},
            {'label': '关闭提示'}, {'label': '关闭提示', 'identifier': 'inspector.close'}]}}
        phone = self.local_phone({'structuredContent': {'selected': True, 'deviceId': 'android:fixture'}}, rows, {}, rows, rows,
                                 {'structuredContent': {'tapped': False}})
        phone.tap('朗读')
        self.assertEqual({'text': '朗读', 'match': 'exact', 'index': 1}, phone.rpc.call_args.args[1]['arguments'])
        with self.assertRaisesRegex(RuntimeError, 'Ambiguous'):
            phone.tap('关闭提示')
        self.assertEqual('phone_list_elements', phone.rpc.call_args.args[1]['name'])
        with self.assertRaisesRegex(RuntimeError, 'did not tap'):
            phone.tap('停止朗读')
        self.assertEqual({'text': '停止朗读', 'match': 'exact'}, phone.rpc.call_args.args[1]['arguments'])

    def test_local_textless_control_requires_exact_xml_identifier(self):
        rows = {'structuredContent': {'elements': [{'label': 'settings.preferBuiltIn'}, {'label': 'jituo_update_check'}]}}
        phone = self.local_phone({'structuredContent': {'ok': True, 'device': 'android:fixture'}}, rows, {}, rows, rows, {}, rows)
        phone.shell.side_effect = ['<hierarchy><node resource-id="settings.preferBuiltIn"/></hierarchy>',
                                   '<hierarchy><node resource-id="other"/></hierarchy>',
                                   '<hierarchy><node resource-id="io.happyclaw.android:id/jituo_update_check" text="检查更新"/></hierarchy>',
                                   '<hierarchy><node text="jituo_update_check"/></hierarchy>']
        phone.tap('settings.preferBuiltIn')
        self.assertEqual({'id': 'settings.preferBuiltIn', 'text': ''}, phone.rpc.call_args.args[1]['arguments'])
        with self.assertRaisesRegex(RuntimeError, 'No MCP target'):
            phone.tap('settings.preferBuiltIn')
        phone.tap('jituo_update_check')
        self.assertEqual({'id': 'io.happyclaw.android:id/jituo_update_check', 'text': ''},
                         phone.rpc.call_args.args[1]['arguments'])
        with self.assertRaisesRegex(RuntimeError, 'No MCP target'):
            phone.tap('jituo_update_check')

    def test_element_reference_zero_and_device_scope(self):
        phone = Phone('test-serial')
        phone.schemas = {'phone_list_elements': {'device_id': {}},
                         'phone_tap_element': {'device_id': {}, 'index': {'type': 'integer'}}}
        phone.rpc = Mock(side_effect=[{'structuredContent': {'elements': [
            {'resource_id': 'pkg:id/composer.voice', 'index': 0, 'text': '语音输入'}]}}, {}])
        phone.tap('composer.voice')
        phone.rpc.assert_called_with('tools/call', {'name': 'phone_tap_element',
                                     'arguments': {'device_id': 'android:test-serial', 'index': 0}})
        phone.listing = Mock(return_value=[node('dictation.confirm')])
        with self.assertRaises(RuntimeError):
            phone.tap('dictation.cancel')
        self.assertEqual(2, phone.rpc.call_count)

    def test_android_and_json_formats_require_actual_state(self):
        data = '<hierarchy><node resource-id="chat.settings" bounds="[5,8][70,94]" selected="false"/></hierarchy>'
        item, = elements(data)
        self.assertFalse(item.flag('selected'))
        self.assertEqual((5, 8, 70, 94), item.bounds())
        self.assertEqual('chat.settings', elements(json.dumps([{'resourceId': 'chat.settings'}]))[0].tag)
        with self.assertRaises(RuntimeError):
            item.flag('checked')
        self.assertEqual([], elements('No accessibility nodes'))

    def test_xml_reply_label_is_scoped_to_its_button(self):
        rows = elements('<hierarchy><node text="已复制"/><node resource-id="pkg:id/reply.copy.a">'
                        '<node text="复制"/></node><node resource-id="reply.copy.b"/></hierarchy>')
        self.assertEqual({'reply.copy.a': '复制', 'reply.copy.b': ''}, {n.tag: n.text for n in rows if n.tag})

    def test_screenshot_requires_image(self):
        phone = Phone('fake')
        image = base64.b64encode(b'\x89PNG\r\n\x1a\ntest').decode()
        phone.call = Mock(side_effect=[{'content': [{'type': 'image', 'data': image}]}, {'content': []}])
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / '001-TC01'
            self.assertEqual('001-TC01.png', phone.screenshot(path))
            with self.assertRaises(RuntimeError):
                phone.screenshot(path)


class AcceptanceTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.phone = Mock()
        self.phone.screenshot.side_effect = lambda path: path.name + '.png'
        self.suite = Suite(self.phone, Path(directory.name), True, True)
        self.suite.pid, self.suite.start = '42', '1800000000.123'
        self.phone.shell.side_effect = lambda command, *args: '42' if command == 'pidof' else ''

    def test_tc01_preserves_overrides_and_rejects_unknown_outputs(self):
        self.assertEqual('reset', display_value('Physical size: 3048x2032', 'size'))
        self.assertEqual('284', display_value('Physical density: 320\nOverride density: 284', 'density'))
        for bad in ('Permission denied', '', 'Physical density: 320\nOverride density: unknown'):
            with self.assertRaises(RuntimeError):
                display_value(bad, 'density')
        for size in (FULL, SPLIT, NARROW):
            self.assertTrue(layout(chat(size), size))
        self.assertFalse(layout(chat(NARROW), FULL))

    def test_default_display_ignores_external_screens_and_rejects_unknown_rotation(self):
        external = 'Display: mDisplayId=7\n  cur=3280x1920 rotation=0\n'
        primary = ('Display: mDisplayId=0 (organized)\n  init=2032x3048 cur=3048x2032 app=3048x1900\n'
                   '  DisplayFrames w=3048 h=2032 r=ROTATION_90\n')
        for output in (external + primary, primary + external):
            self.assertEqual(('3048x2032', 1), default_display(output))
        for output in ('', external, 'cur=3048x2032', 'rotation=1', 'cur=3048x2032 rotation=4',
                       'cur=3048x2032 rotation=1 rotation=0', primary + primary):
            with self.subTest(output=output), self.assertRaises(RuntimeError):
                default_display(output)

    def test_tc01_rotated_pad_runs_both_matrices_and_resets_native_axes(self):
        physical = {'size': '2032x3048', 'density': '360'}
        overrides = {}
        writes = []
        viewports = [COCKPIT, COCKPIT_SPLIT, COCKPIT_NARROW, FULL, SPLIT, NARROW]

        def shell(command, *args):
            if command == 'wm':
                key = args[0]
                if len(args) == 2:
                    writes.append(args)
                    if args[1] == 'reset':
                        overrides.pop(key, None)
                    else:
                        overrides[key] = args[1]
                    return ''
                output = f'Physical {key}: {physical[key]}'
                return output + (f'\nOverride {key}: {overrides[key]}' if key in overrides else '')
            if command == 'dumpsys':
                self.assertEqual(('window', 'displays'), args)
                w, h = overrides.get('size', physical['size']).split('x')
                return f'Display: mDisplayId=0\n  init=2032x3048 cur={h}x{w}\n  mRotation=ROTATION_90'
            return {'date': self.suite.start, 'pidof': '42', 'logcat': ''}[command]

        self.phone.shell.side_effect = shell
        self.phone.tree.side_effect = [chat(FULL), chat(COCKPIT)] + [chat(s) for s in viewports] + [chat(FULL)] * 3
        for i in range(2, 10):
            setattr(self.suite, f'tc{i:02}', Mock())
        self.assertTrue(self.suite.run(), self.suite.report['errors'])
        self.assertEqual('2032x3048', self.suite.report['physicalSize'])
        self.assertEqual(['1920x3280', '1720x2186', '1720x1094', '1600x2560', '1400x1706', '1400x854',
                          'reset', 'reset'], [value for key, value in writes if key == 'size'])
        self.assertEqual(['320'] * 6 + ['reset', 'reset'], [value for key, value in writes if key == 'density'])
        self.assertEqual([('size', 'reset'), ('density', 'reset')], writes[-2:])
        self.assertEqual({}, overrides)
        self.assertFalse(layout(chat(COCKPIT_NARROW), COCKPIT_SPLIT))
        self.assertFalse(layout(chat(COCKPIT_SPLIT), COCKPIT_NARROW))

    def test_resize_rechecks_rotation_and_waits_for_live_display(self):
        self.suite.wm = Mock()
        self.phone.tree.return_value = chat(FULL)
        for rotation, base in [(0, FULL), (1, '1600x2560'), (2, FULL), (3, '1600x2560')]:
            old = f'cur=3048x2032 rotation={rotation}'
            self.phone.shell.side_effect = [old, old, f'cur={FULL} rotation={rotation}', '42', '']
            with patch('jituo_phone_use_e2e.time.sleep') as sleep:
                self.suite.resize(FULL)
            sleep.assert_called_once()
            self.suite.wm.assert_called_with('size', base)

    def test_wrong_logical_size_fails_despite_wm_and_restores_original_overrides(self):
        self.phone.tree.return_value = chat(FULL)
        self.phone.shell.side_effect = [self.suite.start, '42', '42', '',
            'Physical size: 2032x3048\nOverride size: 1800x2700', 'Physical density: 360\nOverride density: 300',
            'cur=2700x1800 rotation=1', '', 'Physical density: 360\nOverride density: 320',
            '', 'Physical size: 2032x3048\nOverride size: 1920x3280', 'cur=1920x3280 rotation=0', '42', '',
            '', 'Physical size: 2032x3048\nOverride size: 1800x2700', '', 'Physical density: 360\nOverride density: 300',
            '42', '']
        with patch('jituo_phone_use_e2e.time.monotonic', side_effect=[0, 0, 6, 7]):
            self.assertFalse(self.suite.run())
        self.assertIn('Expected cur=3280x1920, got cur=1920x3280', self.suite.report['errors'][0])
        self.assertEqual([('wm', 'density', '320'), ('wm', 'size', '1920x3280'),
                          ('wm', 'size', '1800x2700'), ('wm', 'density', '300')],
                         [c.args for c in self.phone.shell.call_args_list if c.args[0] == 'wm' and len(c.args) == 3])

    def test_tc02_requires_ime_chrome_and_visible_controls(self):
        for size in (FULL, NARROW):
            nodes = chat(size, True)
            self.assertTrue(layout(nodes, size, True))
            self.assertFalse(layout(nodes + [node('chat.settings')], size, True))
            next(n for n in nodes if n.tag == 'composer.input').attrs['bounds'] = [0, 0, 10, 0]
            self.assertFalse(layout(nodes, size, True))
        self.assertFalse(layout(chat(NARROW, True) + tabs(), NARROW, True))
        frame = 'InsetsSource: mType=ime mFrame=[0,800][854,1400] mVisible=true'
        self.phone.shell.side_effect = ['mInputShown=true', frame, 'mInputShown=true', frame]
        nodes = chat(NARROW, True)
        self.assertTrue(self.suite.above_keyboard(nodes, NARROW))
        nodes[0].attrs['bounds'] = [30, 700, 300, 810]
        self.assertFalse(self.suite.above_keyboard(nodes, NARROW))

    def tc03_frames(self):
        replies = [node('reply.read.first', '朗读'), node('reply.copy.first', '复制'),
                   node('reply.read.last', '朗读'), node('reply.copy.last', '复制')]
        return [[node('', '展开会话列表')], chat(FULL) + replies, [node('reply.read.last', '停止朗读')], replies]

    def test_tc03_actions_and_stale_speech(self):
        self.phone.tree.side_effect = self.tc03_frames() + [
            [node('', '会话检查器'), node('', '关闭提示'), node('inspector.close', '关闭提示')], chat(FULL)]
        self.phone.listing.return_value = elements('Button "已复制" id="pkg:id/reply.copy.last"')
        self.suite.tc03()
        self.phone.tap.assert_called_with('inspector.close')
        self.assertEqual(['reply.read.last', 'reply.read.last', 'reply.copy.last'],
                         [call.args[0] for call in self.phone.tap.call_args_list[2:5]])
        self.assertEqual(7, self.phone.screenshot.call_count)
        self.phone.tree.side_effect = None
        self.phone.tree.return_value = [node('', '停止朗读')]
        with patch('jituo_phone_use_e2e.time.monotonic', side_effect=[0, 15]):
            with self.assertRaisesRegex(RuntimeError, 'timed out'):
                self.suite.tap('停止朗读', lambda n: not any(i.text == '停止朗读' for i in n))
        self.assertEqual(8, self.phone.screenshot.call_count)

    def test_tc03_rejects_prose_stale_labels_and_feedback_on_another_reply(self):
        for unrelated in [node('', '尚未确认是否已复制文件'), node('', '已复制'),
                          node('reply.copy.first', '已复制'), node('reply.copy.last', '已复制')]:
            with self.subTest(unrelated=unrelated):
                unchanged = [node('reply.copy.last', '复制'), unrelated]
                self.phone.tree.side_effect = self.tc03_frames() + [unchanged]
                self.phone.listing.return_value = unchanged
                with patch('jituo_phone_use_e2e.time.monotonic', side_effect=[0] * 5 + [15]):
                    with self.assertRaisesRegex(RuntimeError, 'timed out at 复制'):
                        self.suite.tc03()
                self.phone.tap.assert_called_with('reply.copy.last')
                self.assertIn('screenshot', self.suite.report['steps'][-1])

    def test_tc03_checks_full_tree_when_compact_feedback_has_no_identifier(self):
        self.phone.tree.side_effect = self.tc03_frames() + [[node('reply.copy.last', '已复制')],
            [node('', '会话检查器'), node('inspector.close')], chat(FULL)]
        self.phone.listing.return_value = [node('', '已复制')]
        self.suite.tc03()
        self.assertEqual(7, self.phone.tree.call_count)

    def test_tc04_rejects_wrong_selection_or_false_banner(self):
        self.assertTrue(selected(tabs(), 'chat'))
        self.assertFalse(selected(tabs('platform'), 'chat'))
        self.suite.case = 'TC04'
        self.phone.tree.return_value = tabs() + [node('shell.reconnect')]
        with self.assertRaisesRegex(RuntimeError, 'Unexpected recovery'):
            self.suite.wait(lambda n: True, 'shortcut')

    def test_tc05_queue_needs_two_items_and_nonempty_body(self):
        for count, body, expected in [(2, '简报', True), (1, '简报', False), (2, ' ', False)]:
            nodes = [node('briefing.progress', f'1 / {count}'), node('briefing.body', body)]
            self.assertEqual(expected, bool(progress(nodes, 1)))
            self.assertFalse(progress(nodes, 2))
        # V2 silent degradation on head units without system Chinese TTS: no red error allowed.
        silent_nodes = [
            node('briefing.progress', '1 / 2'),
            node('briefing.body', '最新简报'),
            node('briefing.silent', '静音要点阅读模式（未检测到语音引擎）'),
            node('briefing.play', '播放'),
        ]
        self.assertTrue(briefing_ready(silent_nodes, 1))
        red_error_nodes = silent_nodes + [node('', '暂时无法朗读，请检查系统语音合成引擎和语音包。')]
        self.assertFalse(briefing_ready(red_error_nodes, 1))

    def test_cockpit_1640x960_requires_wide_timeline_and_three_panes(self):
        base = chat(COCKPIT)
        three_pane = base + [
            node('chat.sidebar', bounds=[160, 0, 816, 1920]),
            node('chat.timeline', bounds=[840, 120, 2512, 1680]),
            node('chat.deck', bounds=[2584, 0, 3280, 1920]),
        ]
        self.assertTrue(layout(three_pane, COCKPIT))
        # Reject regression back to 720dp (1440px @ 320dpi) narrow center column.
        locked_720 = base + [
            node('chat.sidebar', bounds=[160, 0, 816, 1920]),
            node('chat.timeline', bounds=[1100, 120, 2540, 1680]),
            node('chat.deck', bounds=[2584, 0, 3280, 1920]),
        ]
        self.assertFalse(layout(locked_720, COCKPIT))

    def test_tc06_preset_pause_and_extension(self):
        for minutes in (10, 20, 30, 35):
            nodes = [node('rest.status', f'剩余 {minutes - 1:02}:58')]
            self.assertTrue(countdown(nodes, minutes))
            self.assertFalse(countdown(nodes, minutes, True))
            self.assertFalse(countdown(nodes, minutes + 5))
        self.assertTrue(countdown([node('rest.status', '已暂停 34:50')], 35, True))

    def test_tc07_cancels_disclosure_restores_switch_and_guards_clear(self):
        for consent in (False, True):
            self.suite.disposable = consent
            self.suite.shortcut = Mock()
            self.suite.switch = Mock()
            self.suite.scroll_to = Mock(return_value=[node('settings.preferBuiltIn', checked=False)])
            self.suite.restore_voice = Mock()
            self.suite.back = Mock()
            self.phone.tap.reset_mock()
            pending = [node('', '有 1 条离线语音待转写'), node('pending_dictation.retry', enabled=True),
                       node('pending_dictation.clear', enabled=True)]
            prompt = [node('', '清除 1 条暂存语音？'), node('pending_dictation.clear.confirm'), node('pending_dictation.clear.cancel')]
            self.phone.tree.side_effect = [[node('dictation.confirm'), node('dictation.cancel'), node('', '最长 60 秒，超时 45 秒')],
                                           chat(FULL), pending, prompt, pending, prompt, chat(FULL)]
            if consent:
                self.suite.tc07()
            else:
                with self.assertRaisesRegex(RuntimeError, 'synthetic'):
                    self.suite.tc07()
            self.suite.restore_voice.assert_called_once_with(False)
            clear = 'pending_dictation.clear'
            expected = ['composer.voice', 'dictation.cancel'] + ([clear, clear + '.cancel', clear, clear + '.confirm'] if consent else [])
            self.assertEqual(expected, [call.args[0] for call in self.phone.tap.call_args_list])

    def test_tc08_exact_version_and_update_channel(self):
        appearance = [node('appearance.autoNight', checked=False), node('appearance.preview.light')] + [
            node('appearance.mode.' + mode, selected=mode == 'light') for mode in ('system', 'light', 'dark')]
        self.suite.shortcut = Mock(return_value=appearance)
        self.suite.mode, self.suite.switch = Mock(), Mock()
        self.suite.back, self.suite.scroll_to = Mock(), Mock()
        self.phone.shell.side_effect = lambda command, *args: {
            'pidof': '42', 'date': '0630', 'dumpsys': 'versionCode=42 minSdk=28\nversionName=1.2.3'}.get(command, '')
        check = [node('jituo_update_check', '检查更新')]
        hint = [node('jituo_update_unconfigured', '本地构建未配置更新源')]
        full = '1.2.3 (42)'
        for version, enabled, rows, valid in [
            (full, True, check, True), (full, False, hint, True),
            ('版本号 ' + full, True, check, False), ('1.2.30 (42)', True, check, False),
            ('1.2.3', True, check, False), ('1.2.3 (43)', False, hint, False),
            (full, True, [], False), (full, False, check, False), (full, False, [], False),
            (full, True, check + hint, False), (full, False, check + hint, False),
        ]:
            self.suite.updates = enabled
            self.phone.tree.return_value = appearance + [node('settings.version', version)] + rows
            if valid:
                self.suite.tc08()
                self.assertEqual(42, self.suite.report['versionCode'])
            else:
                with patch('jituo_phone_use_e2e.time.monotonic', side_effect=[0, 0, 0, 0, 15]):
                    with self.assertRaisesRegex(RuntimeError, 'timed out at version'):
                        self.suite.tc08()

    def test_tc08_scroll_to_matches_jituo_update_check_by_resource_id(self):
        self.assertTrue(is_tag('jituo_update_check'))
        self.assertTrue(is_tag('settings.version'))
        self.assertFalse(is_tag('检查更新'))
        self.assertFalse(is_tag('语速 1.25x'))
        self.assertTrue(matches_key(node('jituo_update_check', '检查更新'), 'jituo_update_check'))
        self.assertFalse(matches_key(node('', 'jituo_update_check'), 'jituo_update_check'))
        appearance = [node('appearance.autoNight', checked=False), node('appearance.preview.light')] + [
            node('appearance.mode.' + mode, selected=mode == 'light') for mode in ('system', 'light', 'dark')]
        self.suite.shortcut = Mock(return_value=appearance)
        self.suite.mode, self.suite.switch, self.suite.back = Mock(), Mock(), Mock()
        for resource_id in ('jituo_update_check', 'io.happyclaw.android:id/jituo_update_check'):
            swipes = []
            xml = (f'<hierarchy><node resource-id="io.happyclaw.android:id/settings.version" text="1.2.3 (42)"/>'
                   f'<node resource-id="{resource_id}" text="检查更新"/><node text="返回"/></hierarchy>')
            self.phone.tree.side_effect = None
            self.phone.tree.return_value = appearance + elements(xml)
            self.phone.shell.side_effect = lambda command, *args, swipes=swipes: (
                swipes.append((command, *args)) or '' if command == 'input' else
                {'pidof': '42', 'date': '0630', 'dumpsys': 'versionCode=42 minSdk=28\nversionName=1.2.3'}.get(command, ''))
            self.suite.tc08()
            self.assertEqual([], swipes)
        swipes = []
        before = tabs('chat') + elements(
            '<hierarchy><node resource-id="io.happyclaw.android:id/settings.version" text="1.2.3 (42)"/></hierarchy>')
        after = tabs('chat') + elements(
            '<hierarchy><node resource-id="io.happyclaw.android:id/settings.version" text="1.2.3 (42)"/>'
            '<node resource-id="io.happyclaw.android:id/jituo_update_check" text="检查更新"/>'
            '<node text="返回"/></hierarchy>')
        self.phone.shell.side_effect = lambda command, *args: (
            swipes.append((command, *args)) or '' if command == 'input' else
            {'pidof': '42', 'date': '0630', 'dumpsys': 'versionCode=42 minSdk=28\nversionName=1.2.3'}.get(command, ''))
        self.phone.tree.side_effect = lambda: appearance + (after if swipes else before)
        self.suite.tc08()
        self.assertEqual([('input', 'swipe', '1280', '1200', '1280', '480', '400')], swipes)

    def test_tc08_restores_mode_and_night_switch_on_interruption(self):
        nodes = [node('appearance.autoNight', checked=True)] + [
            node('appearance.mode.' + mode, checked=mode == 'dark', checkable=True) for mode in ('dark', 'light', 'system')]
        self.assertTrue(mode_selected(nodes, 'dark'))
        self.assertFalse(mode_selected(nodes, 'light'))
        self.suite.shortcut = Mock(return_value=nodes)
        self.suite.mode, self.suite.switch = Mock(), Mock()
        self.suite.step = Mock(side_effect=KeyboardInterrupt)
        with self.assertRaises(KeyboardInterrupt):
            self.suite.tc08()
        self.suite.mode.assert_called_with('dark')
        self.suite.switch.assert_called_with('appearance.autoNight', True)

    def test_tc09_detects_crash_or_restart_even_when_screenshot_fails(self):
        self.phone.tree.return_value = tabs('agents')
        for pid, crash in [('42', 'FATAL EXCEPTION: main'), ('43', ''), ('', '')]:
            self.phone.shell.side_effect = [pid, crash]
            self.phone.screenshot.side_effect = RuntimeError('no image')
            with self.assertRaises(RuntimeError):
                self.suite.tab('agents')
            self.assertEqual(2, len(self.suite.report['steps'][-1]['errors']))
        self.phone.shell.assert_called_with('logcat', '-b', 'crash', '-d', '-v', 'epoch', '-T', self.suite.start)

    def test_cleanup_refreshes_after_each_overlay_and_restores_chat(self):
        self.phone.tree.side_effect = [[node('inspector.close')],
                                       chat(FULL, True) + [node('reply.read.last', '停止朗读'), node('', '停止朗读')],
                                       chat(FULL, True) + [node('reply.read.last', '朗读')], chat(FULL), chat(FULL)]
        self.suite.cleanup()
        self.assertEqual(['inspector.close', 'reply.read.last', '收起键盘'],
                         [call.args[0] for call in self.phone.tap.call_args_list])
        self.assertEqual([], self.suite.report['errors'])
        self.assertEqual(4, self.phone.screenshot.call_count)

    def test_cleanup_returns_from_shortcuts_and_other_tabs(self):
        for current, target in [(tabs()[1:] + [node('', '返回'), node('', '外观与主题')], '返回'),
                                (tabs('platform'), 'nav.tab.chat')]:
            self.phone.tap.reset_mock()
            self.phone.tree.side_effect = [current, chat(FULL), chat(FULL)]
            self.suite.cleanup()
            self.phone.tap.assert_called_once_with(target)
            self.assertEqual([], self.suite.report['errors'])

    def test_failure_restores_both_overrides_and_persists_report(self):
        self.phone.shell.side_effect = ['1800000000.123', '42', '42', '', 'Physical size: 1800x1200',
                                       'Physical density: 320\nOverride density: 300', '42', '']
        self.phone.tree.return_value = chat(FULL)
        self.suite.tc01 = Mock(side_effect=KeyboardInterrupt)
        self.suite.wm = Mock(side_effect=[RuntimeError('size failed'), None])
        self.assertFalse(self.suite.run())
        self.assertEqual([('size', 'reset'), ('density', '300')], [c.args for c in self.suite.wm.call_args_list])
        report = json.loads((self.suite.out / 'report.json').read_text())
        self.assertEqual('failed', report['status'])
        self.assertEqual(2, len(report['errors']))


if __name__ == '__main__':
    unittest.main()
