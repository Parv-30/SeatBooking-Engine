import { useEffect, useState } from "react";
import { showDetail } from "../../src/api/catalog";
import { showLabel } from "./lib/audit";

/* Shows never change once on sale, so a name is asked for once per visit. */
const known = new Map<string, string>();

/** Film, place and time of each show, from Catalog's public read. A show it cannot name keeps no entry. */
export function useShowNames(showIds: (string | undefined)[]): Map<string, string> {
  const wanted = [...new Set(showIds.filter((id): id is string => !!id))].join(" ");
  const [, setRound] = useState(0);
  useEffect(() => {
    let live = true;
    void (async () => {
      // one at a time: the gateway limits how fast public reads may come
      for (const id of wanted.split(" ").filter((id) => id && !known.has(id))) {
        try {
          known.set(id, showLabel((await showDetail(id)).show));
        } catch {
          continue;
        }
        if (!live) return;
        setRound((n) => n + 1);
      }
    })();
    return () => { live = false; };
  }, [wanted]);
  return known;
}
