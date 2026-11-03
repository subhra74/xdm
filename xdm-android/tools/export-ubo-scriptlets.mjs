// Usage: node tools/export-ubo-scriptlets.mjs <uBlock>/src/js/resources <commit> > app/src/main/assets/adblock/scriptlets/ubo.json
// Exports uBO's built-in scriptlets (src/js/resources) as JSON: name, aliases, deps, world, trust, code.
import { pathToFileURL } from 'node:url';
const [, , resourcesDir, commit] = process.argv;
const { builtinScriptlets } = await import(pathToFileURL(resourcesDir + '/scriptlets.js').href);
const out = builtinScriptlets.map(d => ({
  name: d.name,
  aliases: d.aliases ?? [],
  dependencies: d.dependencies ?? [],
  world: d.world ?? 'MAIN',
  requiresTrust: d.requiresTrust === true,
  fnName: d.fn.name,
  code: d.fn.toString(),
}));
process.stdout.write(JSON.stringify({ upstream: 'uBlock Origin', commit, license: 'GPL-3.0', scriptlets: out }));
