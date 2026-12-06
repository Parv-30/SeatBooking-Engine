# syntax=docker/dockerfile:1
# Build context: the repository root (go.mod replace directives point into libs/).
#   docker build -f services/seat/Dockerfile .
# Pinned by digest: golang:1.26-bookworm and distroless static-debian12:nonroot.
# Go version policy: go.mod states Go 1.25.0 (required by the patched dependencies); the
# release images and CI use the latest 1.26.x patch (>= 1.26.10; stdlib CVE fixes are not in 1.25.x) so the stdlib carries current fixes.
ARG GO_IMAGE=golang:1.26-bookworm@sha256:ea47ee45f1284d60f9cc09cb2c3bb4f508c256b640bd8bb30342ff13d1adcb52
ARG RUN_IMAGE=gcr.io/distroless/static-debian12:nonroot@sha256:afa5c872c891853ca7fcf1f12c3edb23f7eeef36189728842dd51042ff57f7ab

FROM ${GO_IMAGE} AS build
ENV CGO_ENABLED=0 GOOS=linux GOFLAGS=-mod=readonly GOTOOLCHAIN=local
WORKDIR /src
COPY libs/events/ libs/events/
COPY libs/platform/ libs/platform/
COPY services/seat/go.mod services/seat/go.sum services/seat/
RUN cd services/seat && go mod download
COPY services/seat/ services/seat/
RUN --mount=type=cache,target=/root/.cache/go-build \
    cd services/seat && \
    go build -trimpath -ldflags="-s -w" -o /out/seat ./cmd/seat && \
    go build -trimpath -ldflags="-s -w" -o /out/seat-cli ./cmd/seat-cli

FROM ${RUN_IMAGE}
COPY --from=build /out/seat /out/seat-cli /
USER nonroot:nonroot
EXPOSE 8080
ENTRYPOINT ["/seat"]
