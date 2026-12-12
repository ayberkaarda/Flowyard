# syntax=docker/dockerfile:1

# The Go worker (ADR 0012). Build context: worker-go/.
FROM golang:1.27-alpine AS build
WORKDIR /src
COPY go.mod ./
RUN go mod download
COPY . .
ARG VERSION=dev
RUN --mount=type=cache,target=/root/.cache/go-build \
    CGO_ENABLED=0 go build -trimpath -ldflags "-s -w -X main.version=${VERSION}" \
    -o /out/flowyard-worker ./cmd/flowyard-worker

FROM gcr.io/distroless/static-debian12:nonroot
COPY --from=build /out/flowyard-worker /flowyard-worker
USER 65532:65532
EXPOSE 9466
HEALTHCHECK --interval=10s --timeout=3s --start-period=20s --retries=5 CMD ["/flowyard-worker", "health"]
ENTRYPOINT ["/flowyard-worker"]
