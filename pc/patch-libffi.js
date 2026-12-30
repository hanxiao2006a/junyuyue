const fs = require('fs');
const p = 'node_modules/ffi-napi/deps/libffi/libffi.gyp';
let s = fs.readFileSync(p, 'utf8');
if (!s.includes("'call'")) throw new Error('call not found in libffi.gyp');
s = s.split("'call'").join("'cmd', '/c'");
fs.writeFileSync(p, s);
console.log('patched libffi.gyp: call -> cmd /c');
