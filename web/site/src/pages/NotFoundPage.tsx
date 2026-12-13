import { Link } from "react-router";
import { Notice } from "../components/State";

export function NotFoundPage() {
  return (
    <main className="notice-page">
      <Notice title="That page does not exist"
        action={<Link to="/" viewTransition className="button">Back to films</Link>}>
        The address may be old or mistyped.
      </Notice>
    </main>
  );
}
