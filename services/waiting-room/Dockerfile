# syntax=docker/dockerfile:1
# Build context: the repository root (go.mod replace directives point into libs/).
#   docker build -f services/waiting-room/Dockerfile .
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
