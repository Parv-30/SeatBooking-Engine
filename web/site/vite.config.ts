import react from "@vitejs/plugin-react";
import { defineConfig } from "vite";

export default defineConfig({
  plugins: [react()],
  server: {
    // Lets the prototype read real posters from a running Catalog, without CORS or a token.
    proxy: {
      "/live-catalog": {
        target: "http://127.0.0.1:8098",
        rewrite: (path) => path.replace(/^\/live-catalog/, ""),
        // Catalog not running is normal: answer "nothing here" so the browser console stays clean.
        configure: (proxy) => {
          proxy.on("error", (_error, _request, response) => {
            if ("writeHead" in response && !response.headersSent) response.writeHead(204).end();
          });
        },
      },
    },
  },
});
