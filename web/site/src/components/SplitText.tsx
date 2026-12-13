import "./SplitText.css";

/** Letters rise out of a mask, one after another. Screen readers get the plain text. */
export function SplitText({ text, delay = 0, step = 26 }: { text: string; delay?: number; step?: number }) {
  const words = text.split(" ").map((word, i, all) => ({
    word, before: all.slice(0, i).reduce((n, w) => n + w.length, 0),
  }));
  return (
    <>
      <span className="sr-only">{text}</span>
      <span aria-hidden="true">
        {words.map(({ word, before }, w) => (
          <span key={w}>
            <span className="split-word">
              {[...word].map((letter, i) => (
                <span key={i} className="split-letter" style={{ animationDelay: `${delay + (before + i) * step}ms` }}>
                  {letter}
                </span>
              ))}
            </span>{" "}
          </span>
        ))}
      </span>
    </>
  );
}
