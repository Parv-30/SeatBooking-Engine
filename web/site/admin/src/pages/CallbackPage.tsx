import { useEffect, useState } from "react";
import { useNavigate } from "react-router";
import { completeSignIn } from "../../../src/auth/session";
import { Notice } from "../../../src/components/State";
import { manager, useAuth } from "../auth";

/** Where Keycloak sends the browser back to. A failed exchange stops here: retrying by itself would loop. */
export function CallbackPage() {
  const navigate = useNavigate();
  const { signIn } = useAuth();
  const [failed, setFailed] = useState(false);

  useEffect(() => {
    let live = true;
    completeSignIn(manager).then(
      (path) => { if (live) void navigate(path, { replace: true }); },
      () => { if (live) setFailed(true); },
    );
    return () => { live = false; };
  }, [navigate]);

  return failed ? (
    <main className="notice-page">
      <Notice title="Sign in did not finish"
        action={<button type="button" className="button" onClick={() => signIn("/")}>Try again</button>}>
        The link from the sign-in page could not be used. It works only once.
      </Notice>
    </main>
  ) : (
    <main className="loading" role="status" aria-label="Signing you in"><i /><i /><i /></main>
  );
}
