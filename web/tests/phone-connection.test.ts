import { describe, expect, it, vi } from 'vitest';
import { copyToClipboard } from '../src/utils/clipboard';
import { isLoopback, phoneConnectionLink, phoneConnectionOrigin } from '../src/utils/connection';
import { formatLocalDeviceTime } from '../src/utils/format';
import { encodeQr, qrPath } from '../src/utils/qr';
import { buildWebDeviceName } from '../src/utils/session';

describe('phone connection and devices', () => {
  it('accepts a bare LAN address and encodes a Unicode space name without credentials', () => {
    const origin = phoneConnectionOrigin('192.168.1.5:18080');
    expect(origin).toBe('http://192.168.1.5:18080');
    const deepLink = new URL(phoneConnectionLink(origin!, '  雨声 & 书房  ')!);
    expect(deepLink.protocol).toBe('oriva:');
    expect(deepLink.hostname).toBe('connect');
    expect([...deepLink.searchParams]).toEqual([['url', origin], ['name', '雨声 & 书房']]);
    expect(phoneConnectionOrigin('https://oriva.example:8443/')).toBe('https://oriva.example:8443');
    expect(phoneConnectionOrigin('[fd12::5]:18080')).toBe('http://[fd12::5]:18080');
  });

  it('recognizes canonical and alternate loopback literals for both schemes', () => {
    for (const host of [
      'LOCALHOST.', '127.0.0.1', '127.255.254.253', '127.1', '[::1]',
      '[0:0:0:0:0:0:0:1]', '[::ffff:127.0.0.1]', '[::ffff:7f00:1]', '[::FFFF:7FFF:FFFF]',
    ]) {
      expect(isLoopback(host)).toBe(true);
      expect(phoneConnectionOrigin('http://' + host + ':18080')).toBeNull();
      expect(phoneConnectionOrigin('https://' + host + ':18080/api/v1/')).toBeNull();
    }
    expect(isLoopback('::1')).toBe(true);
    expect(isLoopback('[::ffff:128.0.0.1]')).toBe(false);
  });

  it('matches setup path suffixes and limits HTTP to LAN literals and names', () => {
    for (const path of ['', '/', '/api/v1', '/api/v1/']) {
      expect(phoneConnectionOrigin('https://oriva.example' + path)).toBe('https://oriva.example');
      expect(phoneConnectionOrigin('book-room:18080' + path)).toBe('http://book-room:18080');
    }
    for (const host of ['room.local', 'room.lan', '1room', '[::ffff:192.168.1.2]']) {
      expect(phoneConnectionOrigin('http://' + host)).not.toBeNull();
    }
    const credentialUrl = new URL('https://oriva.example');
    credentialUrl.username = 'test-user';
    credentialUrl.password = 'test-value';
    for (const url of [
      'http://8.8.8.8', 'http://oriva.example', 'http://123', 'http://99999999999',
      'http://167772161:18080/api/v1/',
      'http://room.local.', 'http://book-room-', 'http://[::ffff:8.8.8.8]', credentialUrl.href,
      'https://@oriva.example', 'https://oriva.example:0', 'https:///oriva.example',
      'https://oriva.example/api/v1/users', 'https://oriva.example/a/../api/v1',
      'https://oriva.example/%2e', 'https://oriva.example/api/v1/?', 'https://oriva.example/api/v1/#',
      'https://oriva.example?token=test', 'https://oriva.example#secret',
    ]) {
      expect(phoneConnectionOrigin(url)).toBeNull();
    }
  });

  it.each(['http', 'https'])('rejects ambiguous numeric and LAN hosts over %s', (scheme) => {
    for (const input of [
      '2130706433', '213\u00ad0706433', '167772161:18080/api/v1/', '134744072.', '%31%36%37%37%37%32%31%36%31',
      '１６７７７２１６１', 'oriva.local.', 'oriva.LAN.:18080', 'oriva.local%2e',
    ]) {
      expect(phoneConnectionOrigin(scheme + '://' + input), input).toBeNull();
    }
    expect(phoneConnectionOrigin(scheme + '://oriva.local:18080/api/v1/')).toBe(scheme + '://oriva.local:18080');
  });

  it.each(['http', 'https'])('requires canonical dotted IPv4 even after IDNA processing over %s', (scheme) => {
    for (const host of [
      '167\u00ad772161', '167\u200b772\u00ad161', '167%C2%AD772161',
      '10.0.\u00ad0.1', '10.1', '012.0.0.1', '0x0a000001', '10.0.0.1.',
    ]) {
      expect(phoneConnectionOrigin(scheme + '://' + host + ':18080/api/v1/'), JSON.stringify(host)).toBeNull();
    }
    expect(phoneConnectionOrigin(scheme + '://10.0.0.1:18080/api/v1/')).toBe(scheme + '://10.0.0.1:18080');
    expect(phoneConnectionOrigin(scheme + '://书房.local/api/v1/')).toBe(new URL(scheme + '://书房.local').origin);
  });

  it('rejects raw control characters and unmatched surrogates before serializing the name', () => {
    const origin = 'https://oriva.example';
    for (const name of ['\t书房', '书房\r\n', '\u0000书房', '书房\u009f', '\ud800书房', '书房\udc00', '书房\ud800']) {
      expect(phoneConnectionLink(origin, name)).toBeNull();
    }
    const link = phoneConnectionLink(origin, '  书房 📚  ');
    expect(new URL(link!).searchParams.get('name')).toBe('书房 📚');
  });

  it('names common browsers with their OS and formats timezone-less UTC locally', () => {
    expect(buildWebDeviceName('Windows NT 10.0; Chrome/142.0 Safari/537.36')).toBe('Chrome · Windows');
    expect(buildWebDeviceName('Macintosh; Chrome/142.0 Safari/537.36 Edg/142.0')).toBe('Edge · macOS');
    expect(buildWebDeviceName('iPhone; CPU iPhone OS 18; Version/18.0 Mobile/1 Safari/604.1')).toBe('Safari · iOS');
    const instant = new Date('2026-12-01T08:18:00Z');
    const localTime = [instant.getHours(), instant.getMinutes()]
      .map((part) => String(part).padStart(2, '0')).join(':');
    expect(formatLocalDeviceTime('2026-12-01T08:18:00', instant)).toBe('今天 ' + localTime);
    expect(formatLocalDeviceTime('2026-12-01T16:18:00+08:00', instant)).toBe('今天 ' + localTime);
    expect(formatLocalDeviceTime('invalid', instant)).toBe('未知');
  });
});

describe('offline QR', () => {
  it('matches an independent ZXing Model 2 byte-mode matrix', () => {
    const matrix = encodeQr('x')!;
    expect(matrix.map((row) => row.map(Number).join(''))).toEqual([
      '111111100101101111111', '100000100111001000001', '101110101101101011101',
      '101110100101001011101', '101110100010101011101', '100000100000101000001',
      '111111101010101111111', '000000001101100000000', '111011111111011000100',
      '111011010100001000110', '011101111000100010001', '000011011000001000110',
      '111111101100101010100', '000000001101010101001', '111111101101011101111',
      '100000101001110111000', '101110101101011101101', '101110100000001000110',
      '101110101010100010001', '100000101000001000110', '111111101010101010111',
    ]);
    expect(qrPath(matrix).startsWith('M4 4h7v1h-7z')).toBe(true);
  });

  it('handles a long encoded space name and stops at the supported payload limit', () => {
    const origin = 'https://' + Array(4).fill('a'.repeat(61)).join('.') + ':18080';
    expect(encodeQr(phoneConnectionLink(origin, '知'.repeat(80))!)?.length).toBeGreaterThan(93);
    expect(phoneConnectionLink(origin, '知'.repeat(81))).toBeNull();
    expect(phoneConnectionLink(origin, '甲\u0085乙')).toBeNull();
    expect(phoneConnectionLink(origin, '甲'.repeat(100_000))).toBeNull();
    expect(encodeQr('x'.repeat(1171))).not.toBeNull();
    expect(encodeQr('x'.repeat(1172))).toBeNull();
    expect(encodeQr('知'.repeat(391))).toBeNull();
    const encode = vi.spyOn(TextEncoder.prototype, 'encode');
    try {
      expect(encodeQr('知'.repeat(100_000))).toBeNull();
      expect(encode).not.toHaveBeenCalled();
    } finally {
      encode.mockRestore();
    }
  });
});

describe('clipboard fallback', () => {
  it('uses legacy copy inside an open dialog and restores focus after rejection', async () => {
    const clipboard = Object.getOwnPropertyDescriptor(navigator, 'clipboard');
    const execCommand = Object.getOwnPropertyDescriptor(document, 'execCommand');
    const dialog = document.createElement('dialog');
    dialog.open = true;
    const button = document.createElement('button');
    dialog.append(button);
    document.body.append(dialog);
    button.focus();
    const writeText = vi.fn().mockRejectedValue(new Error('Unavailable'));
    const legacy = vi.fn(() => {
      expect(dialog.querySelector('textarea')?.value).toBe('http://192.168.1.5:18080');
      return true;
    });
    Object.defineProperty(navigator, 'clipboard', { value: { writeText }, configurable: true });
    Object.defineProperty(document, 'execCommand', { value: legacy, configurable: true });
    try {
      expect(await copyToClipboard('http://192.168.1.5:18080')).toBe(true);
      expect(writeText).toHaveBeenCalledOnce();
      expect(legacy).toHaveBeenCalledWith('copy');
      expect(document.activeElement).toBe(button);
      expect(dialog.querySelector('textarea')).toBeNull();
    } finally {
      if (clipboard) Object.defineProperty(navigator, 'clipboard', clipboard);
      else Reflect.deleteProperty(navigator, 'clipboard');
      if (execCommand) Object.defineProperty(document, 'execCommand', execCommand);
      else Reflect.deleteProperty(document, 'execCommand');
      dialog.remove();
    }
  });
});
