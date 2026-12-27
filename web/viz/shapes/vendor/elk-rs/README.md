# Vendored ELK WASM

Built from the local `openedges/elk-rs` working tree with a compact geometry-only layered path for eligible long-edge-heavy graphs. Long-edge chains use contiguous arrays instead of millions of `Arc` dummy objects. The vendored glue includes the upstream stack-recovery patch.

Native and WASM node geometry was verified byte-identical on the giant `run-jfr-49` and `run-jfr-50` graphs and on the Class/WL differential corpus.

Rebuild in the fork with `plugins/org.eclipse.elk.js/build.sh`, then copy `dist/wasm/org_eclipse_elk_wasm{,_bg.wasm}` here, or use a fresh CI artifact after verifying output parity. The app itself uses only the vendored files and has no runtime dependency on CI. The generated JS is patched by the upstream build for its WASM stack guard. EPL-2.0; see `LICENSE`.
