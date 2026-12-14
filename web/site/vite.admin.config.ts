import react from "@vitejs/plugin-react";
import { fileURLToPath } from "node:url";
import { defineConfig } from "vite";

const here = (path: string) => fileURLToPath(new URL(path, import.meta.url));

/* The hidden console: its own entry and its own output, the site's dependencies and design. */
export default defineConfig({
  root: here("./admin"),
  envDir: here("."),
  // its own, or the two dev servers would rewrite each other's pre-bundled dependencies
  cacheDir: here("./node_modules/.vite-admin"),
  base: "/admin/",
  plugins: [react()],
  server: { port: 5174, strictPort: true, fs: { allow: [here(".")] } },
  preview: { port: 5174, strictPort: true },
  build: { outDir: here("./dist-admin"), emptyOutDir: true },
});
