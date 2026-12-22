# Vendored ELK WASM

Generated from `kroune/elk-rs` commit `6e68589e508e809989d27237c5ea1e9fc8dfc168` on `opt-linear-segments` (upstream base `openedges/elk-rs@aa8f9b7`). This build preserves ELK coordinates while adding union-find path compression, iterative linear-segment traversal, and cached layer-node snapshots.

The vendored files come from the `optimized-wasm` artifact of GitHub Actions run `50986384458` (CI commit `de1a6e7221d0d47d6117cc1ac12a80c2d0092f5f`). Their complete layout output was verified against the locally tested build on both real graphs.

Rebuild in the fork with `plugins/org.eclipse.elk.js/build.sh`, then copy `dist/wasm/org_eclipse_elk_wasm{,_bg.wasm}` here, or use a fresh CI artifact after verifying output parity. The app itself uses only the vendored files and has no runtime dependency on CI. The generated JS is patched by the upstream build for its WASM stack guard. EPL-2.0; see `LICENSE`.
