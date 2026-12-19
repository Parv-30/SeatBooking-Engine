# syntax=docker/dockerfile:1
# Build context: the repository root (go.mod replace directives point into libs/).
#   docker build -f services/waiting-room/Dockerfile .
# Go version policy: go.mod states Go 1.26.0 (required by the patched dependencies); the
# release images and CI use the latest 1.26.x patch (>= 1.26.10; stdlib CVE fixes) so the stdlib carries current fixes.
ARG GO_IMAGE=golang:1.26-bookworm@sha256:39b7bfce54bd28bb8f0a8e9366dab21886e16a43ef28a182a072e64de713dfa7
ARG RUN_IMAGE=gcr.io/distroless/static-debian12:nonroot@sha256:afa5c872c891853ca7fcf1f12c3edb23f7eeef36189728842dd51042ff57f7ab

FROM ${GO_IMAGE} AS build
ENV CGO_ENABLED=0 GOOS=linux GOFLAGS=-mod=readonly GOTOOLCHAIN=local
WORKDIR /src
COPY libs/events/ libs/events/
COPY libs/platform/ libs/platform/
COPY services/waiting-room/go.mod services/waiting-room/go.sum services/waiting-room/
RUN cd services/waiting-room && go mod download
COPY services/waiting-room/ services/waiting-room/
RUN --mount=type=cache,target=/root/.cache/go-build \
    cd services/waiting-room && \
    go build -trimpath -ldflags="-s -w" -o /out/waiting-room ./cmd/waiting-room

FROM ${RUN_IMAGE}
COPY --from=build /out/waiting-room /waiting-room
USER nonroot:nonroot
EXPOSE 8080
ENTRYPOINT ["/waiting-room"]
