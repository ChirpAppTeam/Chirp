FROM golang:1.27.5-alpine3.25 AS source
RUN apk add --no-cache ca-certificates tzdata
ENV TZ=Asia/Hong_Kong
WORKDIR /src
COPY go.mod go.sum ./
RUN go mod download

# Local full suite only. The release image has no dependency on this stage.
FROM source AS test
COPY rust-toolchain.toml /tmp/chirp-toolchain.toml
RUN apk add --no-cache build-base git rustup python3 && \
    rustup-init -y --no-modify-path --profile minimal --default-toolchain "$(sed -n 's/^channel = "\(.*\)"/\1/p' /tmp/chirp-toolchain.toml)"
ENV PATH=/root/.cargo/bin:${PATH}
COPY cmd ./cmd
COPY internal ./internal
COPY Client/apple/MLS/native ./Client/apple/MLS/native
COPY docs/voice-frame-ratchet-vectors.json docs/voice-frame-state-vectors.json ./docs/
COPY scripts ./scripts
COPY deploy ./deploy
CMD ["sh", "-c", "go test -race -count=1 -timeout=30m ./... && go vet ./..."]

FROM source AS build
ENV CGO_ENABLED=0 GOFLAGS=-trimpath
COPY cmd ./cmd
COPY internal ./internal
COPY scripts/identity-vectors ./scripts/identity-vectors
RUN --mount=type=cache,target=/root/.cache/go-build \
    go test -short ./... && go vet ./...
ARG CHIRP_VERSION=0.14.0-dev
RUN --mount=type=cache,target=/root/.cache/go-build \
    go build -ldflags "-s -w -X main.version=${CHIRP_VERSION}" -o /out/chirp ./cmd/chirp
RUN mkdir -p /runtime/data/attachments /runtime/app/log && chown -R 65532:65532 /runtime && chmod 700 /runtime/data /runtime/data/attachments /runtime/app/log

FROM scratch AS app
COPY --from=source /usr/share/zoneinfo/Asia/Hong_Kong /usr/share/zoneinfo/Asia/Hong_Kong
COPY --from=source /usr/share/zoneinfo/Asia/Hong_Kong /etc/localtime
ENV TZ=Asia/Hong_Kong
COPY --from=build /runtime/ /
USER 65532:65532
COPY --from=build /out/chirp /usr/local/bin/chirp
ENV CHIRP_DATABASE_PATH=/data/chirp.db CHIRP_LISTEN_ADDR=0.0.0.0:18115
WORKDIR /app
EXPOSE 18115/tcp
ENTRYPOINT ["/usr/local/bin/chirp"]
CMD ["serve"]

FROM app AS public
LABEL org.opencontainers.image.licenses="AGPL-3.0-only" \
      org.opencontainers.image.source="https://github.com/YouZiFeiLe/Chirp"
COPY LICENSE /usr/share/doc/chirp/LICENSE
