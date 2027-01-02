"""Local phone-use stdio client. All interactions are scoped to one Android device."""
import base64
import json
import os
import re
import select
import subprocess
import time
from dataclasses import dataclass
from xml.etree import ElementTree


def require(condition, message):
    if not condition:
        raise RuntimeError(message)


def is_tag(key):
    return (bool(key) and key[0].isascii() and key[0].isalpha() and
            not any(c.isspace() for c in key) and ('.' in key or '_' in key))


@dataclass
class Node:
    tag: str
    text: str
    ref: object
    attrs: dict

    def flag(self, key):
        value = str(self.attrs.get(key)).lower()
        require(value in ('true', 'false'), f'Missing {key} for {self.tag}')
        return value == 'true'

    def bounds(self):
        raw = self.attrs.get('bounds', self.attrs.get('rect'))
        if isinstance(raw, dict):
            if 'right' in raw:
                return tuple(raw[k] for k in ('left', 'top', 'right', 'bottom'))
            x, y = raw['x'], raw['y']
            return x, y, x + raw['width'], y + raw['height']
        values = re.findall(r'-?\d+', str(raw))
        require(len(values) == 4, f'Missing bounds for {self.tag}')
        return tuple(map(int, values))


def elements(data):
    """Accept structuredContent, JSON text and Android hierarchy XML."""
    if isinstance(data, str):
        if '<hierarchy' in data:
            xml = data[data.index('<hierarchy'):data.index('</hierarchy>') + len('</hierarchy>')]
            rows = []
            for item in ElementTree.fromstring(xml).iter('node'):
                row = item.attrib
                # Android may expose the Text inside a tagged Compose button as a
                # separate child. Never borrow a label from a sibling or the page.
                tag = row.get('resource-id', '').split(':id/')[-1]
                if tag.startswith(('reply.copy.', 'reply.read.')) and not row.get('text'):
                    labels = [child.get('text') for child in item.iter('node') if child.get('text')]
                    if len(labels) == 1:
                        row = dict(row, text=labels[0])
                rows.append(row)
            return elements(rows)
        try:
            return elements(json.loads(data))
        except json.JSONDecodeError:
            # Compact local listings may omit the row number or expose only an id.
            nodes = []
            for line in data.splitlines():
                number = re.match(r'^\s*\[?(\d+)[\].:)]+\s*', line)
                # Only standalone quoted labels are tap targets. Do not match words
                # inside chat text or treat an id="..." attribute as the label.
                identifier = re.search(r'\bid="([^"]+)"', line)
                label = re.search(r'(?:^|\s)"((?:[^"\\]|\\.)*)"', line)
                if number or identifier or label:
                    raw = identifier[1] if identifier else ''
                    nodes.append(Node(raw.split(':id/')[-1], label[1] if label else '',
                                      int(number[1]) if number else None, {'id': raw} if raw else {}))
            return nodes
    if isinstance(data, list):
        return [node for item in data for node in elements(item)]
    if not isinstance(data, dict):
        return []
    children = []
    for key in ('elements', 'nodes', 'children', 'items', 'rows', 'result', 'data'):
        if key in data:
            children.extend(elements(data[key]))
    tag = (data.get('resourceId') or data.get('resource_id') or data.get('resource-id') or
           data.get('identifier') or (data.get('id') if isinstance(data.get('id'), str) else '') or '')
    labels = ('text', 'label', 'contentDescription', 'content_desc', 'content-desc')
    text = ' '.join(dict.fromkeys(str(data[k]) for k in labels if data.get(k))) or str(data.get('name') or '')
    ref = next((data[k] for k in ('element_id', 'elementId', 'ref', 'index', 'id') if k in data), None)
    if tag or text:
        children.insert(0, Node(tag.split(':id/')[-1], text, ref, data))
    return children


def adb(*args):
    return subprocess.run(['adb', *args], text=True, capture_output=True, check=True, timeout=20).stdout.strip()


def resolve_device(requested):
    """Bind one online adb transport to one hardware ID before starting MCP."""
    devices = {}
    for line in adb('devices').splitlines():
        if not line.strip() or line.startswith('List of devices attached'):
            continue
        fields = line.split()
        require(len(fields) >= 2 and fields[0] not in devices, 'Ambiguous adb devices response')
        devices[fields[0]] = fields[1]

    endpoint = ':' in requested or '_adb-tls-connect._tcp' in requested
    if endpoint or requested in devices:
        require(devices.get(requested) == 'device', 'Requested adb transport missing or offline')

    hardware = {}
    for serial, state in devices.items():
        if state != 'device':
            continue
        value = adb('-s', serial, 'shell', 'getprop', 'ro.serialno')
        require(re.fullmatch(r'[\w.-]+', value) and value.lower() != 'unknown',
                'Cannot verify Android hardware serial')
        hardware[serial] = value

    target = hardware[requested] if endpoint else requested
    matches = [serial for serial, value in hardware.items() if value == target]
    require(len(matches) == 1, 'Missing or ambiguous Android hardware serial')
    # A hardware ID that names a different adb transport would make MCP selection ambiguous.
    require(target not in devices or matches[0] == target, 'Android serial mismatch')
    return matches[0], 'android:' + target


def selection_confirmed(result, device, verified_endpoint=None):
    """Only accept identities bound to the same transport by resolve_device."""
    allowed = (device, verified_endpoint) if verified_endpoint else (device,)
    if result.get('isError') or result.get('error'):
        return False
    status = result.get('structuredContent') or {}
    fields = ('device', 'deviceId', 'device_id')
    flags = ('ok', 'success', 'selected')
    metadata = ('name', 'deviceName', 'device_name', 'model', 'platform', 'os',
                'osVersion', 'os_version', 'version', 'serial', 'udid', 'brand', 'manufacturer',
                'delivery', 'operationId', 'trace')
    if not isinstance(status, dict) or status.keys() - set(fields + flags + metadata):
        return False
    if any(status[k] is not True for k in flags if k in status):
        return False
    if 'platform' in status and str(status['platform']).lower() != 'android':
        return False
    serials = allowed + tuple(value.removeprefix('android:') for value in allowed)
    if any(status[k] not in serials for k in ('serial', 'udid') if k in status):
        return False
    ids = [status[k] for k in fields if k in status]
    if any(value not in allowed for value in ids):
        return False
    structured_ok = bool(ids) and any(status.get(k) is True for k in flags)
    content = result.get('content') or []
    if not content:
        # A bare device field can just echo the requested target.
        return structured_ok
    if not isinstance(content, list) or len(content) != 1 or not isinstance(content[0], dict):
        return False
    if content[0].get('type') != 'text' or not isinstance(content[0].get('text'), str):
        return False
    text = content[0]['text'].strip()
    if not text or '\n' in text or '\r' in text:
        return False
    if re.search(r'(?:失败|错误|离线|未找到|\bfailed\b|\boffline\b|\berror\b)', text, re.I):
        return False
    mentioned = re.findall(r'android:[\w.:-]+', text)
    if not mentioned:
        return structured_ok
    if len(mentioned) != 1 or mentioned[0] not in allowed:
        return False
    if structured_ok:
        return True
    target = re.escape(mentioned[0])
    meta = r'(?:[^()\n（），,\s][^()\n（）]*[,，] *)?'
    suffix = r'(?:[,，]\s*之后[^()\n（）]*)?[。.]?'
    return bool(re.fullmatch(
        rf'(?:已切换到|已经在控制) *(?:{target}|[^()\n（），,\s][^()\n（），,]*(?:\({meta}{target}\)|（{meta}{target}）)){suffix}',
        text,
    ))


class Phone:
    def __init__(self, serial):
        self.requested = serial
        self.mcp_device_id = 'android:' + serial
        self.adb_serial = None
        self.selected = False
        self.selection_failed = False
        self.sequence = 0
        self.buffer = b''

    def shell(self, *args):
        require(self.adb_serial, 'No verified adb transport')
        return adb('-s', self.adb_serial, 'shell', *args)

    def __enter__(self):
        self.adb_serial, self.mcp_device_id = resolve_device(self.requested)
        self.proc = subprocess.Popen(['phone-use', 'mcp', '--local'], stdin=subprocess.PIPE,
                                     stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
                                     env={**os.environ, 'ANDROID_SERIAL': self.adb_serial})
        try:
            self.rpc('initialize', {'protocolVersion': '2025-03-26', 'capabilities': {},
                                    'clientInfo': {'name': 'android-e2e', 'version': '1'}})
            self.rpc('notifications/initialized', {}, notify=True)
            self.schemas = {tool['name']: (tool.get('inputSchema') or {}).get('properties') or {}
                            for tool in self.rpc('tools/list', {})['tools']}
            self.selected = False
            self.selection_failed = False
            for tool in ('phone_list_elements', 'phone_tap_element', 'phone_screenshot'):
                require(tool in self.schemas, f'Missing MCP tool {tool}')
                if not self.device_field(tool):
                    require('device' in self.schemas.get('phone_select_device', {}),
                            'Missing MCP device selector')
            return self
        except BaseException:
            self.close()
            raise

    def __exit__(self, *_):
        self.close()

    def close(self):
        self.proc.stdin.close()
        try:
            self.proc.wait(timeout=3)
        except subprocess.TimeoutExpired:
            self.proc.kill()
            self.proc.wait()
        self.proc.stdout.close()

    def rpc(self, method, params, notify=False):
        self.sequence += 1
        request = {'jsonrpc': '2.0', 'method': method, 'params': params}
        if not notify:
            request['id'] = self.sequence
        self.proc.stdin.write(json.dumps(request).encode() + b'\n')
        self.proc.stdin.flush()
        if notify:
            return
        deadline = time.monotonic() + 30
        while time.monotonic() < deadline:
            if b'\n' not in self.buffer:
                if not select.select([self.proc.stdout], [], [], max(0, deadline - time.monotonic()))[0]:
                    break
                chunk = os.read(self.proc.stdout.fileno(), 65536)
                require(chunk, 'phone-use closed stdio')
                self.buffer += chunk
                continue
            line, self.buffer = self.buffer.split(b'\n', 1)
            result = json.loads(line)
            if result.get('id') == self.sequence:
                require('result' in result and not result['result'].get('isError'),
                        f"phone-use failed during {params.get('name', method)}")
                return result['result']
        raise TimeoutError(f'phone-use timed out during {method}')

    def field(self, tool, *names):
        for name in names:
            if name in self.schemas[tool]:
                return name
        raise RuntimeError(f'{tool} lacks {names[0]}')

    def device_field(self, tool):
        return next((k for k in ('device_id', 'deviceId', 'device') if k in self.schemas[tool]), None)

    def call(self, tool, **args):
        require(not self.selection_failed, 'MCP device selection previously failed')
        device = self.mcp_device_id
        field = self.device_field(tool)
        if field:
            args[field] = device
        elif not self.selected:
            # Block even the finally-block screenshot after a rejected or interrupted selection.
            self.selection_failed = True
            result = self.rpc('tools/call', {'name': 'phone_select_device', 'arguments': {'device': device}})
            endpoint = 'android:' + self.requested if self.requested == self.adb_serial else None
            require(selection_confirmed(result, device, endpoint), 'MCP did not confirm the requested Android device')
            self.selected = True
            self.selection_failed = False
        return self.rpc('tools/call', {'name': tool, 'arguments': args})

    def listing(self):
        tool = 'phone_list_elements'
        props = self.schemas[tool]
        options = {k: False for k in ('clickable_only', 'interactive_only') if k in props}
        if 'limit' in props:
            options['limit'] = min(1000, int(props['limit'].get('maximum', 1000)))
        result = self.call(tool, **options)
        data = result.get('structuredContent')
        require(not isinstance(data, dict) or not data.get('truncated'), 'Incomplete MCP element list')
        nodes = elements(data)
        if not nodes:
            nodes = elements('\n'.join(c['text'] for c in result.get('content', []) if c['type'] == 'text'))
        require(nodes, 'phone_list_elements returned no recognizable elements')
        return nodes

    def tree(self):
        nodes = self.listing()
        # Compact MCP output may omit flags, bounds, or static labels. Never infer selection.
        incomplete_reply = any(n.tag.startswith(('reply.copy.', 'reply.read.')) and not n.text for n in nodes)
        if incomplete_reply or not any(n.tag and 'bounds' in n.attrs and 'selected' in n.attrs and 'checked' in n.attrs for n in nodes):
            nodes = elements(self.shell('uiautomator', 'dump', '/dev/tty'))
            require(nodes, 'Empty Android accessibility hierarchy')
        return nodes

    def tap(self, key):
        tool = 'phone_tap_element'
        props = self.schemas[tool]
        nodes = self.listing()
        hits = [n for n in nodes if n.tag == key]
        if not hits and 'id' in props and 'text' in props and is_tag(key):
            # A compact list can omit textless switches and editors. Only trust an exact id.
            hits = [n for n in elements(self.shell('uiautomator', 'dump', '/dev/tty')) if n.tag == key]
        if not hits and not is_tag(key):
            hits = [n for n in nodes if n.text.strip() == key]
        require(hits, f'No MCP target for {key}')
        node = hits[-1]  # Last visible assistant reply for repeated read/copy actions.
        require(len(hits) == 1 or key in ('朗读', '复制'), f'Ambiguous MCP target for {key}')
        require(str(node.attrs.get('enabled')).lower() != 'false', f'Disabled target {key}')
        raw_id = next((node.attrs[k] for k in ('resource-id', 'resource_id', 'resourceId', 'identifier', 'id')
                       if isinstance(node.attrs.get(k), str) and node.attrs[k].split(':id/')[-1] == key), key)
        if 'text' in props:
            # index is relative to the exact query, never an absolute list/XML index.
            if node.tag == key:
                identifier = self.field(tool, 'id', 'resource_id')
                query = {'text': '', identifier: raw_id}
            else:
                query = {'text': key, 'match': 'exact'}
            if len(hits) > 1:
                query['index'] = len(hits) - 1
            require(query.keys() <= props.keys(), 'Unsupported MCP tap query')
            result = self.call(tool, **query)
            status = result.get('structuredContent') or {}
            require(status.get('tapped') is not False and status.get('success') is not False,
                    f'MCP did not tap {key}')
            return
        if 'resource_id' in props and node.tag == key:
            return self.call(tool, resource_id=raw_id)
        field = self.field(tool, 'element_id', 'elementId', 'index', 'element_index', 'ref', 'id', 'element')
        value = node.attrs.get(field, node.ref)
        require(value is not None, f'Missing MCP element reference for {key}')
        if props[field].get('type') == 'string':
            value = str(value)
        self.call(tool, **{field: value})

    def screenshot(self, path):
        result = self.call('phone_screenshot')
        image = next((c for c in result['content'] if c['type'] == 'image'), None)
        require(image, 'Missing MCP screenshot')
        data = base64.b64decode(image['data'], validate=True)
        require(data.startswith((b'\x89PNG\r\n\x1a\n', b'\xff\xd8\xff')), 'Invalid screenshot')
        target = path.with_suffix('.png' if data.startswith(b'\x89') else '.jpg')
        target.write_bytes(data)
        return target.name
