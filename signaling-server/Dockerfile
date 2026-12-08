# Build stage: compile the zero-dependency signaling server.
FROM golang:1.23-alpine AS build
WORKDIR /src
COPY go.mod ./
COPY *.go ./
RUN CGO_ENABLED=0 go build -trimpath -ldflags="-s -w" -o /out/signaling .

# Runtime stage: minimal static image (server is plain HTTP behind Caddy).
FROM gcr.io/distroless/static-debian12:nonroot
COPY --from=build /out/signaling /signaling
USER nonroot
EXPOSE 8080
ENTRYPOINT ["/signaling"]
