declare module 'node:fs' {
  export interface Dirent {
    name: string;
    isDirectory(): boolean;
  }
  export function readdirSync(path: string, options: { withFileTypes: true }): Dirent[];
  export function readFileSync(path: string, encoding: 'utf-8'): string;
  export function readFileSync(path: string): Uint8Array<ArrayBuffer>;
}

declare module 'node:crypto' {
  export const webcrypto: Crypto;
}

declare module 'node:vm' {
  export function runInNewContext(source: string, globals: Record<string, unknown>): unknown;
}

declare module 'node:buffer' {
  export const Blob: typeof globalThis.Blob;
}

declare module 'node:path' {
  export function resolve(...paths: string[]): string;
  export function join(...paths: string[]): string;
  export function dirname(p: string): string;
}

declare module 'node:url' {
  export function fileURLToPath(url: string): string;
}
