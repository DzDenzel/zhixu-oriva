import { describe, expect, it } from 'vitest';
import { formatLocalDeviceTime, formatLocalEventTime, formatMinutes, formatPreciseDuration } from '../src/utils/format';

describe('formatLocalDeviceTime', () => {
  it.each([
    '2026-12-02T00:28:00+08:00',
    '2026-12-01T16:28:00Z',
    '2026-12-01T16:28:00+00:00',
    '2026-12-02T00:28:00.123+08:00',
    '2026-12-02T00:28:00.123456789+08:00',
    '2026-12-02 00:28:00+08:00',
    ' 2026-12-01 16:28:00 ',
    '2026-12-01T11:28:00-05:00',
  ])('converts %s to the browser-local time of the same instant', (value) => {
    const instant = new Date('2026-12-01T16:28:00Z');
    const time = instant.toTimeString().slice(0, 5);
    expect(formatLocalDeviceTime(value, instant)).toBe(`今天 ${time}`);
  });

  it('uses the local year when a timestamp crosses the year boundary', () => {
    const now = new Date(2027, 0, 1, 0, 28);
    expect(formatLocalDeviceTime(new Date(2026, 11, 31, 23, 57).toISOString(), now))
      .toBe('2026-12-31 23:57');
    expect(formatLocalDeviceTime(new Date(2027, 0, 2, 3, 4).toISOString(), now))
      .toBe('01-02 03:04');
    expect(formatLocalDeviceTime(now.toISOString(), now)).toBe('今天 00:28');
  });

  it.each([null, undefined, 42, '', '  ', 'invalid', '2026-13-01T16:28:00Z', '2026-12-01T16:28:00+99:00'])(
    'shows an unknown label for %s',
    (value) => expect(formatLocalDeviceTime(value)).toBe('未知'),
  );
});

describe('formatLocalEventTime', () => {
  it('preserves offset-less wall time and converts an explicit offset', () => {
    const now = new Date(2026, 11, 2, 0, 28);
    expect(formatLocalEventTime('2026-12-02T00:28:00', now)).toBe('今天 00:28');
    expect(formatLocalEventTime(now.toISOString(), now)).toBe('今天 00:28');
  });

  it.each([null, undefined, 42, {}, 'invalid'])('shows an unknown label for %s', (value) => {
    expect(formatLocalEventTime(value)).toBe('未知');
  });
});

describe('formatMinutes', () => {
  it.each([null, undefined, '12', Number.NaN, Infinity])('shows unknown duration for %s', (value) => {
    expect(formatMinutes(value)).toBe('时长未知');
  });
});

describe('formatPreciseDuration', () => {
  it.each([
    [0, undefined, '0 分钟'],
    [0, 0, '0 分钟'],
    [0, 1, '1 秒'],
    [0, 59, '59 秒'],
    [1, 60, '1 分钟'],
    [1, 61, '1 分 1 秒'],
    [9, 599, '9 分 59 秒'],
    [10, 600, '10 分钟'],
    [65, 3905, '1 小时 5 分'],
    [12, undefined, '12 分钟'],
    [12, Number.NaN, '12 分钟'],
    [12, '66', '12 分钟'],
    [undefined, 0, '0 分钟'],
    [null, 27, '27 秒'],
    [Number.NaN, 120, '2 分钟'],
    [undefined, 605, '10 分钟'],
    [undefined, undefined, '时长未知'],
    [null, Infinity, '时长未知'],
    [Number.NaN, '27', '时长未知'],
    [undefined, -1, '时长未知'],
  ])('formats %s minutes and %s seconds as %s', (minutes, seconds, expected) => {
    expect(formatPreciseDuration(minutes, seconds)).toBe(expected);
  });
});
