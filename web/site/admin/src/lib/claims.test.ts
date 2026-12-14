import { describe, expect, it } from "vitest";
import { claims, needsLogin } from "./claims";

const token = (body: object) => `h.${btoa(JSON.stringify(body)).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "")}.s`;

describe("claims", () => {
  it("reads the roles and the sign-in time", () => {
    expect(claims(token({ realm_access: { roles: ["admin"] }, auth_time: 100 }))).toEqual({ roles: ["admin"], authTime: 100 });
  });
  it("reads nothing from what is not a token", () => {
    expect(claims("garbage")).toEqual({ roles: [], authTime: null });
    expect(claims(null)).toEqual({ roles: [], authTime: null });
  });
  it("asks to sign in again after four minutes, or when the time is unknown", () => {
    expect(needsLogin(token({ auth_time: 1000 }), 1240)).toBe(false);
    expect(needsLogin(token({ auth_time: 1000 }), 1241)).toBe(true);
    expect(needsLogin(token({}), 1000)).toBe(true);
  });
});
