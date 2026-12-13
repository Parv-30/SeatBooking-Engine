/* The line for a show in high demand: your place as one number, and the people ahead as dots. */
import { motion } from "motion/react";
import { type CSSProperties, useEffect, useEffectEvent, useRef, useState } from "react";
import { Link, useNavigate, useParams } from "react-router";
import { ApiError } from "../api/http";
import { joinQueue, leaveQueue, queueStatus } from "../api/queue";
import type { ShowDetail } from "../api/types";
import { RequireAuth, useAuth } from "../auth/auth";
import { useSecondsLeft } from "../components/Countdown";
import { RollingNumber } from "../components/RollingNumber";
import { Failed, Notice } from "../components/State";
import { showById } from "../data/catalog";
import { useCredit, useLoad } from "../data/store";
import { dayName, relativeDay, timeOfDay } from "../lib/format";
import { saveAdmission } from "../lib/holding";
import { dotKeys, ordinal, type QueueView, waitText, watchQueue } from "../lib/queueWatch";
import { usePalette, usePosterSrc } from "../lib/usePoster";
import "./WaitingRoomPage.css";

const SPRING = { type: "spring", stiffness: 200, damping: 24 } as const;

function Cooldown({ until }: { until: number }) {
  const seconds = useSecondsLeft(until);
  return (
    <Notice title="You just left this line">
      You can join again in <b className="num">{seconds}</b> {seconds === 1 ? "second" : "seconds"}. It happens by itself.
    </Notice>
  );
}

function Place({ view }: { view: Extract<QueueView, { phase: "queued" }> }) {
  const { position, served, waitSeconds, shaky } = view;
  const suffix = ordinal(position).slice(String(position).length);
  return (
    <>
      <p className="sr-only" aria-live="polite">You are {ordinal(position)} in line. {waitText(waitSeconds)}.</p>
      <div className="place" aria-hidden="true">
        <span className="place-lead">You are</span>
        <span className="place-number"><RollingNumber text={String(position)} /><sup>{suffix}</sup></span>
        <span className="place-lead">in line</span>
      </div>
      <ol className="dots" aria-hidden="true">
        {dotKeys(position, served).map((key) => (
          <motion.li layout key={key} transition={SPRING} initial={{ opacity: 0, scale: 0 }} animate={{ opacity: 1, scale: 1 }} />
        ))}
        <motion.li layout key="you" className="you" transition={SPRING}><span>You</span></motion.li>
      </ol>
      <p className="wait">{waitText(waitSeconds)}</p>
      <p className="keep" role="status">
        {shaky ? "The box office missed a beat. Asking again." : "Keep this page open. Your seats are chosen next."}
      </p>
    </>
  );
}

function Line({ detail: { show } }: { detail: ShowDetail }) {
  const { showId } = show;
  const { user, token } = useAuth();
  const navigate = useNavigate();
  const [view, setView] = useState<QueueView>({ phase: "joining" });
  const queue = useRef<ReturnType<typeof watchQueue> | null>(null);
  const [leaving, setLeaving] = useState(false);

  const bearer = useEffectEvent(async () => {
    const value = await token();
    if (!value) throw new ApiError(401, "UNAUTHORIZED", {});
    return value;
  });

  useEffect(() => {
    // deferred, so that a mount that is undone at once does not join
    const start = setTimeout(() => {
      queue.current = watchQueue({
        join: async () => joinQueue(showId, await bearer()),
        status: async () => queueStatus(showId, await bearer()),
        emit: setView,
      });
    });
    return () => {
      clearTimeout(start);
      void queue.current?.stop();
      queue.current = null;
    };
  }, [showId]);

  const enter = useEffectEvent((admitted: Extract<QueueView, { phase: "admitted" }>) => {
    saveAdmission(showId, {
      admissionToken: admitted.admissionToken, expiresAt: admitted.expiresAt, owner: user!.id,
    });
    void navigate(`/shows/${showId}`, { replace: true, viewTransition: true });
  });
  useEffect(() => { if (view.phase === "admitted") enter(view); }, [view]);

  const leave = async () => {
    setLeaving(true);
    await queue.current?.stop();
    const value = await token();
    // a place that could not be given up lapses by itself once nothing asks for it
    if (value) await leaveQueue(showId, value).catch(() => undefined);
    void navigate(`/movies/${show.movieId}`, { viewTransition: true });
  };

  return (
    <div className="line">
      {view.phase === "queued" && <Place view={view} />}
      {view.phase === "joining" && (
        <div className="loading" role="status" aria-label="Joining the line"><i /><i /><i /></div>
      )}
      {view.phase === "admitted" && <Notice title="Your turn">Opening the seat map.</Notice>}
      {view.phase === "cooldown" && <Cooldown until={view.until} />}
      {view.phase === "retrying" && (
        <Notice title={view.full ? "The line is full" : "The box office is busy"}>Trying again in a moment.</Notice>
      )}
      {view.phase === "out" && (
        <Notice title="You lost your place"
          action={<button type="button" className="button" onClick={() => queue.current?.rejoin()}>Join again</button>}>
          The page went quiet for too long and the line moved on.
        </Notice>
      )}
      {view.phase === "failed" && <Failed what="The line" onRetry={() => queue.current?.rejoin()} />}
      {view.phase !== "admitted" && (
        <button type="button" className="button quiet leave" disabled={leaving} onClick={leave}>Leave the queue</button>
      )}
    </div>
  );
}

function Room({ detail }: { detail: ShowDetail }) {
  const { show } = detail;
  const [src, onError] = usePosterSrc({ title: show.movieTitle, posterUrl: show.posterUrl });
  const palette = usePalette(src);
  return (
    <main className="queue" style={{ "--poster-a": palette.a, "--poster-b": palette.b } as CSSProperties}>
      <div className="queue-shapes" aria-hidden="true"><i /><i /><i /></div>
      <header className="ticket-line">
        <img src={src} alt="" crossOrigin="anonymous" onError={onError} style={{ viewTransitionName: "poster" }} />
        <div>
          <Link to={`/movies/${show.movieId}`} viewTransition className="back">All showtimes</Link>
          <h1>{show.movieTitle}</h1>
          <p>
            {show.venueName}, {show.screenName}, {show.city}. {relativeDay(show.startsAt, show.venueTz)},{" "}
            {dayName(show.startsAt, show.venueTz)} at {timeOfDay(show.startsAt, show.venueTz)}
          </p>
        </div>
      </header>
      <Line detail={detail} />
    </main>
  );
}

export function WaitingRoomPage() {
  const { showId = "" } = useParams();
  const { data, sample, error, retry } = useLoad(`show:${showId}`, () => showById(showId));
  useCredit(data?.attribution);

  if (error) {
    return (
      <main className="notice-page">
        {error.status === 404 ? (
          <Notice title="That show is not on sale"
            action={<Link to="/movies" viewTransition className="button">All films</Link>}>
            It may have started already.
          </Notice>
        ) : <Failed what="This show" onRetry={retry} />}
      </main>
    );
  }
  if (!data) return <main className="loading" role="status" aria-label="Loading"><i /><i /><i /></main>;
  if (import.meta.env.DEV && sample) {
    return (
      <main className="notice-page">
        <Notice title="Sample films have no queue"
          action={<Link to={`/shows/${showId}`} viewTransition className="button">See the seats</Link>}>
          The box office is not answering.
        </Notice>
      </main>
    );
  }
  return <RequireAuth><Room key={data.show.showId} detail={data} /></RequireAuth>;
}
