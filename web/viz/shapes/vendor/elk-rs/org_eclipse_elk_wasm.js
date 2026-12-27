/* @ts-self-types="./org_eclipse_elk_wasm.d.ts" */

/**
 * @returns {string}
 */
export function compact_allocator_stats() {
    let deferred1_0;
    let deferred1_1;
    try {
        const ret = wasm.compact_allocator_stats();
        deferred1_0 = ret[0];
        deferred1_1 = ret[1];
        return getStringFromWasm0(ret[0], ret[1]);
    } finally {
        wasm.__wbindgen_free_command_export(deferred1_0, deferred1_1, 1);
    }
}

/**
 * @returns {string}
 */
export function compact_phase_metrics() {
    let deferred1_0;
    let deferred1_1;
    try {
        const ret = wasm.compact_phase_metrics();
        deferred1_0 = ret[0];
        deferred1_1 = ret[1];
        return getStringFromWasm0(ret[0], ret[1]);
    } finally {
        wasm.__wbindgen_free_command_export(deferred1_0, deferred1_1, 1);
    }
}

/**
 * @returns {string}
 */
export function compact_phase_times() {
    let deferred1_0;
    let deferred1_1;
    try {
        const ret = wasm.compact_phase_times();
        deferred1_0 = ret[0];
        deferred1_1 = ret[1];
        return getStringFromWasm0(ret[0], ret[1]);
    } finally {
        wasm.__wbindgen_free_command_export(deferred1_0, deferred1_1, 1);
    }
}

/**
 * @returns {string}
 */
export function compact_work_times() {
    let deferred1_0;
    let deferred1_1;
    try {
        const ret = wasm.compact_work_times();
        deferred1_0 = ret[0];
        deferred1_1 = ret[1];
        return getStringFromWasm0(ret[0], ret[1]);
    } finally {
        wasm.__wbindgen_free_command_export(deferred1_0, deferred1_1, 1);
    }
}

/**
 * Ensure the reusable input scratch buffer has at least `min_cap` bytes and return its
 * byte offset in WASM linear memory.
 *
 * Callers must re-fetch `wasm_memory().buffer` after calling this function, since
 * growing the scratch buffer can grow linear memory and detach prior views.
 * @param {number} min_cap
 * @returns {number}
 */
export function io_input_ptr(min_cap) {
    const ret = wasm.io_input_ptr(min_cap);
    return ret >>> 0;
}

/**
 * Return the byte offset of the reusable output scratch buffer in WASM linear memory.
 * Valid immediately after `layout_json_io` or `layout_binary_io` returns `Ok(out_len)`.
 * @returns {number}
 */
export function io_output_ptr() {
    const ret = wasm.io_output_ptr();
    return ret >>> 0;
}

/**
 * Return all registered layout algorithms as a JSON array string.
 * @returns {string}
 */
export function known_layout_algorithms() {
    let deferred2_0;
    let deferred2_1;
    try {
        const ret = wasm.known_layout_algorithms();
        var ptr1 = ret[0];
        var len1 = ret[1];
        if (ret[3]) {
            ptr1 = 0; len1 = 0;
            throw takeFromExternrefTable0(ret[2]);
        }
        deferred2_0 = ptr1;
        deferred2_1 = len1;
        return getStringFromWasm0(ptr1, len1);
    } finally {
        wasm.__wbindgen_free_command_export(deferred2_0, deferred2_1, 1);
    }
}

/**
 * Return all registered layout categories as a JSON array string.
 * @returns {string}
 */
export function known_layout_categories() {
    let deferred2_0;
    let deferred2_1;
    try {
        const ret = wasm.known_layout_categories();
        var ptr1 = ret[0];
        var len1 = ret[1];
        if (ret[3]) {
            ptr1 = 0; len1 = 0;
            throw takeFromExternrefTable0(ret[2]);
        }
        deferred2_0 = ptr1;
        deferred2_1 = len1;
        return getStringFromWasm0(ptr1, len1);
    } finally {
        wasm.__wbindgen_free_command_export(deferred2_0, deferred2_1, 1);
    }
}

/**
 * Return all registered layout options as a JSON array string.
 * @returns {string}
 */
export function known_layout_options() {
    let deferred2_0;
    let deferred2_1;
    try {
        const ret = wasm.known_layout_options();
        var ptr1 = ret[0];
        var len1 = ret[1];
        if (ret[3]) {
            ptr1 = 0; len1 = 0;
            throw takeFromExternrefTable0(ret[2]);
        }
        deferred2_0 = ptr1;
        deferred2_1 = len1;
        return getStringFromWasm0(ptr1, len1);
    } finally {
        wasm.__wbindgen_free_command_export(deferred2_0, deferred2_1, 1);
    }
}

/**
 * Run ELK layout on a binary-encoded graph written into `[0..input_len]` of the reusable
 * input buffer. Writes the binary response into the reusable output buffer and returns
 * its byte length.
 * @param {number} input_len
 * @returns {number}
 */
export function layout_binary_io(input_len) {
    const ret = wasm.layout_binary_io(input_len);
    if (ret[2]) {
        throw takeFromExternrefTable0(ret[1]);
    }
    return ret[0] >>> 0;
}

/**
 * Run ELK layout on a JSON graph string.
 *
 * - `graph_json`: ELK graph in JSON format
 * - `options_json`: global layout options as JSON object (merged as defaults)
 *
 * Returns the laid-out graph as a JSON string.
 * @param {string} graph_json
 * @param {string} options_json
 * @returns {string}
 */
export function layout_json(graph_json, options_json) {
    let deferred4_0;
    let deferred4_1;
    try {
        const ptr0 = passStringToWasm0(graph_json, wasm.__wbindgen_malloc_command_export, wasm.__wbindgen_realloc_command_export);
        const len0 = WASM_VECTOR_LEN;
        const ptr1 = passStringToWasm0(options_json, wasm.__wbindgen_malloc_command_export, wasm.__wbindgen_realloc_command_export);
        const len1 = WASM_VECTOR_LEN;
        const ret = wasm.layout_json(ptr0, len0, ptr1, len1);
        var ptr3 = ret[0];
        var len3 = ret[1];
        if (ret[3]) {
            ptr3 = 0; len3 = 0;
            throw takeFromExternrefTable0(ret[2]);
        }
        deferred4_0 = ptr3;
        deferred4_1 = len3;
        return getStringFromWasm0(ptr3, len3);
    } finally {
        wasm.__wbindgen_free_command_export(deferred4_0, deferred4_1, 1);
    }
}

/**
 * Run ELK layout on UTF-8 JSON byte slices (avoids JS char-by-char encoding loop
 * for large graphs when callers encode with `TextEncoder` or Node `Buffer`).
 * @param {Uint8Array} graph_utf8
 * @param {Uint8Array} options_utf8
 * @returns {string}
 */
export function layout_json_bytes(graph_utf8, options_utf8) {
    let deferred4_0;
    let deferred4_1;
    try {
        const ptr0 = passArray8ToWasm0(graph_utf8, wasm.__wbindgen_malloc_command_export);
        const len0 = WASM_VECTOR_LEN;
        const ptr1 = passArray8ToWasm0(options_utf8, wasm.__wbindgen_malloc_command_export);
        const len1 = WASM_VECTOR_LEN;
        const ret = wasm.layout_json_bytes(ptr0, len0, ptr1, len1);
        var ptr3 = ret[0];
        var len3 = ret[1];
        if (ret[3]) {
            ptr3 = 0; len3 = 0;
            throw takeFromExternrefTable0(ret[2]);
        }
        deferred4_0 = ptr3;
        deferred4_1 = len3;
        return getStringFromWasm0(ptr3, len3);
    } finally {
        wasm.__wbindgen_free_command_export(deferred4_0, deferred4_1, 1);
    }
}

/**
 * Run ELK layout on UTF-8 JSON written into the reusable input buffer:
 * `graph_json` at `[0..graph_len]` and `options_json` at `[graph_len..graph_len + options_len]`.
 *
 * Writes the resulting UTF-8 JSON into the reusable output buffer and returns its byte length.
 * @param {number} graph_len
 * @param {number} options_len
 * @returns {number}
 */
export function layout_json_io(graph_len, options_len) {
    const ret = wasm.layout_json_io(graph_len, options_len);
    if (ret[2]) {
        throw takeFromExternrefTable0(ret[1]);
    }
    return ret[0] >>> 0;
}

/**
 * Run the same layout as `layout_json_io`, but return only `{id, x, y}` for each root child.
 * This avoids transferring and parsing a large graph when the renderer draws edges directly.
 * @param {number} graph_len
 * @param {number} options_len
 * @returns {number}
 */
export function layout_positions_json_io(graph_len, options_len) {
    const ret = wasm.layout_positions_json_io(graph_len, options_len);
    if (ret[2]) {
        throw takeFromExternrefTable0(ret[1]);
    }
    return ret[0] >>> 0;
}

/**
 * @returns {string}
 */
export function mimalloc_stats() {
    let deferred1_0;
    let deferred1_1;
    try {
        const ret = wasm.mimalloc_stats();
        deferred1_0 = ret[0];
        deferred1_1 = ret[1];
        return getStringFromWasm0(ret[0], ret[1]);
    } finally {
        wasm.__wbindgen_free_command_export(deferred1_0, deferred1_1, 1);
    }
}

/**
 * Expose the exports of the WebAssembly instance to JS, among them the `__stack_pointer`
 * global (`build.rs`). A layout that fails ends in a trap, which leaves the stack pointer where
 * the failing call was: about 4 KB of the 1 MiB stack for an error, up to all of it for a graph
 * that is too deep. JS sets the pointer back to its value between calls after an error;
 * otherwise every later call fails once the stack is used up.
 * @returns {any}
 */
export function wasm_exports() {
    const ret = wasm.wasm_exports();
    return ret;
}

/**
 * Expose the module's WebAssembly linear memory to JS (works for both `--target web`
 * and `--target nodejs` bindings) for zero-copy linear-memory I/O.
 * @returns {any}
 */
export function wasm_memory() {
    const ret = wasm.wasm_memory();
    return ret;
}

function __wbg_get_imports() {
    const import0 = {
        __proto__: null,
        __wbg_Error_4577686b3a6d9b3a: function(arg0, arg1) {
            const ret = Error(getStringFromWasm0(arg0, arg1));
            return ret;
        },
        __wbg___wbindgen_exports_72f426f93528e2b0: function() {
            const ret = wasm;
            return ret;
        },
        __wbg___wbindgen_memory_f1258f0b3cab52b2: function() {
            const ret = wasm.memory;
            return ret;
        },
        __wbg___wbindgen_throw_39bc967c0e5a9b58: function(arg0, arg1) {
            throw new Error(getStringFromWasm0(arg0, arg1));
        },
        __wbg_now_63dbc0a6919f29ad: function() {
            const ret = Date.now();
            return ret;
        },
        __wbindgen_init_externref_table: function() {
            const table = wasm.__wbindgen_externrefs;
            const offset = table.grow(4);
            table.set(0, undefined);
            table.set(offset + 0, undefined);
            table.set(offset + 1, null);
            table.set(offset + 2, true);
            table.set(offset + 3, false);
        },
    };
    return {
        __proto__: null,
        "./org_eclipse_elk_wasm_bg.js": import0,
    };
}

function getStringFromWasm0(ptr, len) {
    ptr = ptr >>> 0;
    return decodeText(ptr, len);
}

let cachedUint8ArrayMemory0 = null;
function getUint8ArrayMemory0() {
    if (cachedUint8ArrayMemory0 === null || cachedUint8ArrayMemory0.byteLength === 0) {
        cachedUint8ArrayMemory0 = new Uint8Array(wasm.memory.buffer);
    }
    return cachedUint8ArrayMemory0;
}

function passArray8ToWasm0(arg, malloc) {
    const ptr = malloc(arg.length * 1, 1) >>> 0;
    getUint8ArrayMemory0().set(arg, ptr / 1);
    WASM_VECTOR_LEN = arg.length;
    return ptr;
}

function passStringToWasm0(arg, malloc, realloc) {
    if (realloc === undefined) {
        const buf = cachedTextEncoder.encode(arg);
        const ptr = malloc(buf.length, 1) >>> 0;
        getUint8ArrayMemory0().subarray(ptr, ptr + buf.length).set(buf);
        WASM_VECTOR_LEN = buf.length;
        return ptr;
    }

    let len = arg.length;
    let ptr = malloc(len, 1) >>> 0;

    const mem = getUint8ArrayMemory0();

    let offset = 0;

    for (; offset < len; offset++) {
        const code = arg.charCodeAt(offset);
        if (code > 0x7F) break;
        mem[ptr + offset] = code;
    }
    if (offset !== len) {
        if (offset !== 0) {
            arg = arg.slice(offset);
        }
        ptr = realloc(ptr, len, len = offset + arg.length * 3, 1) >>> 0;
        const view = getUint8ArrayMemory0().subarray(ptr + offset, ptr + len);
        const ret = cachedTextEncoder.encodeInto(arg, view);

        offset += ret.written;
        ptr = realloc(ptr, len, offset, 1) >>> 0;
    }

    WASM_VECTOR_LEN = offset;
    return ptr;
}

function takeFromExternrefTable0(idx) {
    const value = wasm.__wbindgen_externrefs.get(idx);
    wasm.__externref_table_dealloc_command_export(idx);
    return value;
}

let cachedTextDecoder = new TextDecoder('utf-8', { ignoreBOM: true, fatal: true });
cachedTextDecoder.decode();
const MAX_SAFARI_DECODE_BYTES = 2146435072;
let numBytesDecoded = 0;
function decodeText(ptr, len) {
    numBytesDecoded += len;
    if (numBytesDecoded >= MAX_SAFARI_DECODE_BYTES) {
        cachedTextDecoder = new TextDecoder('utf-8', { ignoreBOM: true, fatal: true });
        cachedTextDecoder.decode();
        numBytesDecoded = len;
    }
    return cachedTextDecoder.decode(getUint8ArrayMemory0().subarray(ptr, ptr + len));
}

const cachedTextEncoder = new TextEncoder();

if (!('encodeInto' in cachedTextEncoder)) {
    cachedTextEncoder.encodeInto = function (arg, view) {
        const buf = cachedTextEncoder.encode(arg);
        view.set(buf);
        return {
            read: arg.length,
            written: buf.length
        };
    };
}

let WASM_VECTOR_LEN = 0;

let wasmModule, wasm;
function __wbg_finalize_init(instance, module) {
    wasm = instance.exports;
    wasmModule = module;
    cachedUint8ArrayMemory0 = null;
    wasm.__wbindgen_start();
    elkRecordStackTop();
    return wasm;
}

async function __wbg_load(module, imports) {
    if (typeof Response === 'function' && module instanceof Response) {
        if (typeof WebAssembly.instantiateStreaming === 'function') {
            try {
                return await WebAssembly.instantiateStreaming(module, imports);
            } catch (e) {
                const validResponse = module.ok && expectedResponseType(module.type);

                if (validResponse && module.headers.get('Content-Type') !== 'application/wasm') {
                    console.warn("`WebAssembly.instantiateStreaming` failed because your server does not serve Wasm with `application/wasm` MIME type. Falling back to `WebAssembly.instantiate` which is slower. Original error:\n", e);

                } else { throw e; }
            }
        }

        const bytes = await module.arrayBuffer();
        return await WebAssembly.instantiate(bytes, imports);
    } else {
        const instance = await WebAssembly.instantiate(module, imports);

        if (instance instanceof WebAssembly.Instance) {
            return { instance, module };
        } else {
            return instance;
        }
    }

    function expectedResponseType(type) {
        switch (type) {
            case 'basic': case 'cors': case 'default': return true;
        }
        return false;
    }
}

function initSync(module) {
    if (wasm !== undefined) return wasm;


    if (module !== undefined) {
        if (Object.getPrototypeOf(module) === Object.prototype) {
            ({module} = module)
        } else {
            console.warn('using deprecated parameters for `initSync()`; pass a single object instead')
        }
    }

    const imports = __wbg_get_imports();
    if (!(module instanceof WebAssembly.Module)) {
        module = new WebAssembly.Module(module);
    }
    const instance = new WebAssembly.Instance(module, imports);
    return __wbg_finalize_init(instance, module);
}

async function __wbg_init(module_or_path) {
    if (wasm !== undefined) return wasm;


    if (module_or_path !== undefined) {
        if (Object.getPrototypeOf(module_or_path) === Object.prototype) {
            ({module_or_path} = module_or_path)
        } else {
            console.warn('using deprecated parameters for the initialization function; pass a single object instead')
        }
    }

    if (module_or_path === undefined) {
        module_or_path = new URL('org_eclipse_elk_wasm_bg.wasm', import.meta.url);
    }
    const imports = __wbg_get_imports();

    if (typeof module_or_path === 'string' || (typeof Request === 'function' && module_or_path instanceof Request) || (typeof URL === 'function' && module_or_path instanceof URL)) {
        module_or_path = fetch(module_or_path);
    }

    const { instance, module } = await __wbg_load(await module_or_path, imports);

    return __wbg_finalize_init(instance, module);
}

export { initSync, __wbg_init as default };

// Added by scripts/patch-wasm-glue.js: a new instance of the module, after a trap.
let elkReplacing = null;
let elkFailed = false;
let elkAttempt = 0;
let elkStackTop = null;
let elkFailure;
function elkRecordStackTop() {
    if (elkStackTop === null && wasm.__stack_pointer) {
        elkStackTop = wasm.__stack_pointer.value;
    }
}
function elkStart(instance) {
    const previous = wasm;
    try {
        __wbg_finalize_init(instance, wasmModule);
    } catch (error) {
        wasm = previous;
        cachedUint8ArrayMemory0 = null;
        throw error;
    }
    elkFailed = false;
    elkFailure = undefined;
    return wasm;
}
export function __elk_reinstantiate(synchronous) {
    elkFailed = true;
    if (synchronous) {
        let started;
        try {
            started = elkStart(new WebAssembly.Instance(wasmModule, __wbg_get_imports()));
        } catch (error) {
            elkFailure = error;
            throw error;
        }
        // A replacement that is still running is not started when it ends, and none waits for it.
        elkAttempt += 1;
        elkReplacing = null;
        return started;
    }
    if (elkReplacing === null) {
        const attempt = ++elkAttempt;
        const replacing = WebAssembly.instantiate(wasmModule, __wbg_get_imports())
            .then((instance) => attempt === elkAttempt ? elkStart(instance) : wasm)
            .catch((error) => {
                if (attempt === elkAttempt) {
                    elkFailure = error;
                }
                throw error;
            })
            .finally(() => {
                if (elkReplacing === replacing) {
                    elkReplacing = null;
                }
            });
        elkReplacing = replacing;
    }
    return elkReplacing;
}
export function __elk_replacing() { return elkReplacing; }
export function __elk_failed() { return elkFailed; }
export function __elk_memory() { return wasm.memory; }
export function __elk_stack_top() { return elkStackTop; }
export function __elk_failure() { return elkFailure; }
