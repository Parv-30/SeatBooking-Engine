# syntax=docker/dockerfile:1
# Build context: the repository root (go.mod replace directives point into libs/).
#   docker build -f services/seat/Dockerfile .
# Pinned by digest: golang:1.24-bookworm and distroless static-debian12:nonroot.
# Go version policy: go.mod and the CI test matrix state the minimum tested Go (1.23); the
# release images are built with this newer toolchain (stdlib fixes), and CI also tests
# the service on Go 1.24.
ARG GO_IMAGE=golang:1.24-bookworm@sha256:1a6d4452c65dea36aac2e2d606b01b4a029ec90cc1ae53890540ce6173ea77ac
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
