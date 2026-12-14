import { type AuditItem, when } from "./lib/audit";

/** The four columns search and trace share: when, what (with its payload), from, who. */
export function EventCells({ item }: { item: AuditItem }) {
  return (
    <>
      <td className="num">{when(item.occurredAt)}</td>
      <td>
        <details>
          <summary>{item.kind === "GAP" ? `Missing events ${item.aggregateSeq} to ${item.aggregateSeqTo}` : item.type}</summary>
          <pre>{JSON.stringify(item.payload ?? {}, null, 2)}</pre>
        </details>
      </td>
      <td>{item.producer}</td>
      <td>{item.actor ? `${item.actor.role} ${item.actor.id}` : ""}</td>
    </>
  );
}
