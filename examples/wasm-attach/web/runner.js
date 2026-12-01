// Browser runner shared by index.html and page2.html.
(async () => {
    const out = document.getElementById("out");
    const { instance } = await WebAssembly.instantiateStreaming(fetch("../wasm/lib.wasm"));
    let i = 0;
    setInterval(() => {
        const steps = instance.exports.tick(i);
        out.textContent = `${document.title} — tick ${i}: collatz(${27 + i}) took ${steps} steps`;
        i++;
    }, 1000);
})();
