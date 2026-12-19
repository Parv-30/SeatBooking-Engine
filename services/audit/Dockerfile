# syntax=docker/dockerfile:1
# Build context: the repository root (go.mod replace directives point into libs/).
#   docker build -f services/audit/Dockerfile .
# Pinned by digest; see services/seat/Dockerfile for the Go version policy.
ARG GO_IMAGE=golang:1.26-bookworm@sha256:39b7bfce54bd28bb8f0a8e9366dab21886e16a43ef28a182a072e64de713dfa7
ARG RUN_IMAGE=gcr.io/distroless/static-debian12:nonroot@sha256:afa5c872c891853ca7fcf1f12c3edb23f7eeef36189728842dd51042ff57f7ab

FROM ${GO_IMAGE} AS build
ENV CGO_ENABLED=0 GOOS=linux GOFLAGS=-mod=readonly GOTOOLCHAIN=local
WORKDIR /src
COPY libs/events/ libs/events/
COPY libs/platform/ libs/platform/
COPY services/audit/go.mod services/audit/go.sum services/audit/
RUN cd services/audit && go mod download
COPY services/audit/ services/audit/
RUN --mount=type=cache,target=/root/.cache/go-build \
    cd services/audit && \
    go build -trimpath -ldflags="-s -w" -o /out/audit ./cmd/audit
# Checkpoint files live outside the database; the volume takes this directory's owner.
RUN mkdir -p /out/data

FROM ${RUN_IMAGE}
COPY --from=build /out/audit /
COPY --from=build --chown=65532:65532 /out/data /var/lib/audit
USER nonroot:nonroot
EXPOSE 8080
ENTRYPOINT ["/audit"]
