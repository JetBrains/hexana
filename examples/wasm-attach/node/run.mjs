// Node.js runner: loads the freestanding module and calls tick() once per
// second from a timer, so the event loop (and the inspector) stays free.
import { readFile } from "node:fs/promises";

const bytes = await readFile(new URL("../wasm/lib.wasm", import.meta.url));
const { instance } = await WebAssembly.instantiate(bytes);

let i = 0;
setInterval(() => {
    const steps = instance.exports.tick(i);
    console.log(`tick ${i}: collatz(${27 + i}) took ${steps} steps`);
    i++;
}, 1000);
console.log(`pid ${process.pid}: ticking; attach the debugger now (Ctrl+C to stop)`);
