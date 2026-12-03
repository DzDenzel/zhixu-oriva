import type { UserPlugin } from '../types';
import type { StoreEntry } from './session';

export interface InstalledPluginUpdate {
  kind: 'version' | 'digest-refresh' | 'unavailable';
  entry: StoreEntry | null;
  addedCapabilities: string[];
}

function parsePluginVersionParts(version: string): { numeric: number[]; hasSuffix: boolean } | null {
  const cleaned = version.trim().replace(/^v/i, '');
  if (!cleaned) return null;
  const suffixIdx = cleaned.search(/[-+]/);
  const main = suffixIdx >= 0 ? cleaned.slice(0, suffixIdx) : cleaned;
  const parts = main.split('.');
  if (!parts.length || !parts.every((part) => /^\d+$/.test(part))) return null;
  return { numeric: parts.map(Number), hasSuffix: suffixIdx >= 0 };
}

export function comparePluginVersions(left: string, right: string): number {
  if (left === right) return 0;
  const a = parsePluginVersionParts(left);
  const b = parsePluginVersionParts(right);
  if (a && b) {
    const length = Math.max(a.numeric.length, b.numeric.length);
    for (let i = 0; i < length; i += 1) {
      const av = a.numeric[i] ?? 0;
      const bv = b.numeric[i] ?? 0;
      if (av !== bv) return av > bv ? 1 : -1;
    }
    if (a.hasSuffix !== b.hasSuffix) return a.hasSuffix ? -1 : 1;
    return 0;
  }
  return left.localeCompare(right, undefined, { numeric: true });
}

export function pickLatestCatalogEntry(entries: StoreEntry[]): StoreEntry | null {
  if (!entries.length) return null;
  return [...entries].sort((a, b) => comparePluginVersions(b.version, a.version))[0] ?? null;
}

export function isInstalledSameSource(entry: StoreEntry, installs: readonly UserPlugin[]): boolean {
  return installs.some(
    (install) => !install.deleted && install.pluginId === entry.id && install.sourceId === entry.sourceId,
  );
}

export function resolveInstalledPluginUpdate(
  install: UserPlugin,
  catalog: readonly StoreEntry[],
  unavailableIds: readonly string[],
  currentCapabilities?: readonly string[] | null,
): InstalledPluginUpdate | null {
  const sameSource = catalog.filter(
    (entry) => entry.id === install.pluginId && entry.sourceId === install.sourceId,
  );
  const newer = pickLatestCatalogEntry(
    sameSource.filter((entry) => comparePluginVersions(entry.version, install.pluginVersion) > 0),
  );
  const exact = sameSource.find((entry) => entry.version === install.pluginVersion) ?? null;
  const baselineCaps = currentCapabilities ?? exact?.requiredCapabilities ?? [];
  const diffCaps = (entry: StoreEntry) =>
    currentCapabilities || exact
      ? entry.requiredCapabilities.filter((cap) => !baselineCaps.includes(cap))
      : [];

  if (newer) {
    return {
      kind: 'version',
      entry: newer,
      addedCapabilities: diffCaps(newer),
    };
  }
  if (unavailableIds.includes(install.pluginId)) {
    if (exact) {
      return {
        kind: 'digest-refresh',
        entry: exact,
        addedCapabilities: diffCaps(exact),
      };
    }
    return {
      kind: 'unavailable',
      entry: null,
      addedCapabilities: [],
    };
  }
  return null;
}

export function countPendingPluginUpdates(
  installs: readonly UserPlugin[],
  catalog: readonly StoreEntry[],
  unavailableIds: readonly string[],
): number {
  return installs.filter((install) => {
    if (install.deleted) return false;
    const update = resolveInstalledPluginUpdate(install, catalog, unavailableIds);
    return update?.kind === 'version' || update?.kind === 'digest-refresh';
  }).length;
}
