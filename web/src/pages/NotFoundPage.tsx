import { Link } from 'react-router';

export function NotFoundPage() {
  return (
    <section className="card empty" aria-labelledby="nf-title">
      <h1 id="nf-title" className="disp empty__title">Nothing lives here.</h1>
      <p>The address doesn't match a page. Runs, workflows and dead letters are one click away.</p>
      <div>
        <Link to="/runs" className="btn primary">
          Go to runs
        </Link>
      </div>
    </section>
  );
}
