import "./RollingNumber.css";

/** Each digit is a strip that rolls to its new value. */
export function RollingNumber({ text }: { text: string }) {
  const chars = [...text];
  return (
    <span className="roll num" role="text" aria-label={text}>
      {chars.map((char, i) => {
        const key = chars.length - i; // keyed from the right so units stay units
        return /\d/.test(char) ? (
          <span className="roll-window" aria-hidden="true" key={key}>
            <span className="roll-strip" style={{ transform: `translateY(${-Number(char) * 10}%)` }}>
              {"0123456789".split("").map((d) => <span key={d}>{d}</span>)}
            </span>
          </span>
        ) : (
          <span aria-hidden="true" key={key}>{char}</span>
        );
      })}
    </span>
  );
}
