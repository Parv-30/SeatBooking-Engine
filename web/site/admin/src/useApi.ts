import { useCallback } from "react";
import { request, type RequestOptions } from "../../src/api/http";
import { useAuth } from "./auth";

export function useApi() {
  const { token } = useAuth();
  return useCallback(
    async <T,>(path: string, options: RequestOptions = {}) => request<T>(path, { ...options, token: await token() }),
    [token],
  );
}
