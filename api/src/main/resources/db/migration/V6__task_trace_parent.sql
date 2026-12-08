-- W3C trace context (the "traceparent" header value) of the request that created the task's run. A worker starts
-- its task span as a child of it, so one trace spans the API request and every task it caused. NULL when tracing
-- is off or the request was not sampled.
ALTER TABLE task_instance
    ADD COLUMN trace_parent text CHECK (trace_parent IS NULL OR length(trace_parent) <= 128);
