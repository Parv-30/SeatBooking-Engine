import react from "@vitejs/plugin-react";
import { defineConfig } from "vitest/config";

export default defineConfig({
  plugins: [react()],
  // e2e/ holds Playwright flows, which need the running stack (make web-e2e)
  test: { include: ["src/**/*.test.{ts,tsx}", "admin/src/**/*.test.{ts,tsx}"] },
});
