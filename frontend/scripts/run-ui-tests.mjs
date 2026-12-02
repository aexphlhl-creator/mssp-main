import * as esbuild from '../node_modules/esbuild/lib/main.js';
import { spawn } from 'node:child_process';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const testSource = path.resolve(__dirname, '../tests/commvaultClientHealth.test.tsx');
const testOut = path.resolve(__dirname, '../tests/commvaultClientHealth.compiled-test.cjs');

console.log('Compiling test with esbuild (CJS)...');
await esbuild.build({
  entryPoints: [testSource],
  bundle: true,
  outfile: testOut,
  format: 'cjs',
  platform: 'node',
  target: 'node20',
  define: {
    'import.meta.env.VITE_API_BASE_URL': 'undefined'
  },
  banner: {
    js: 'if (typeof globalThis.localStorage === "undefined") { globalThis.localStorage = { getItem: () => null, setItem: () => {}, removeItem: () => {}, clear: () => {}, length: 0, key: () => null }; }\nif (typeof globalThis.window === "undefined") { globalThis.window = { location: { pathname: "/", href: "" } }; }'
  },
  external: [
    'react',
    'react/jsx-runtime',
    'react-dom',
    'react-dom/server',
    'node:test',
    'node:assert/strict',
    'axios'
  ]
});

console.log('Running test with node --test...');
const child = spawn('node', ['--test', testOut], { stdio: 'inherit' });
child.on('close', (code) => {
  process.exit(code ?? 0);
});
