import { Link } from 'react-router';
import { PageHeader } from '../components/PageHeader';

export function NotFoundPage() {
  return (
    <div className="page">
      <PageHeader title="Not found" description="This page does not exist." />
      <p>
        <Link className="text-link" to="/runs">
          Back to runs
        </Link>
      </p>
    </div>
  );
}
