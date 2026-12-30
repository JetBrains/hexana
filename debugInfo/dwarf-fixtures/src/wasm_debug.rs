// Source of rust-dwarf5.wasm, see README.md.
#![no_std]
#![no_main]

#[panic_handler]
fn panic(_info: &core::panic::PanicInfo) -> ! {
    loop {}
}

#[no_mangle]
#[inline(never)]
pub extern "C" fn rust_add(left: i32, right: i32) -> i32 {
    let sum = left ^ right;
    sum
}

#[no_mangle]
#[inline(never)]
pub extern "C" fn rust_mix(seed: i32, mask: i32) -> i32 {
    let mixed = rust_add(seed, mask);
    let masked = mixed & mask;
    masked
}
