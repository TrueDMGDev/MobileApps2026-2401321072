FROM golang:1.27.4 AS build
WORKDIR /src
COPY go.mod go.sum ./
RUN go mod download
COPY . .
RUN CGO_ENABLED=0 go build -trimpath -o /deckline-relay ./cmd/deckline-relay
FROM scratch
COPY --from=build /etc/ssl/certs/ca-certificates.crt /etc/ssl/certs/ca-certificates.crt
COPY --from=build /deckline-relay /deckline-relay
USER 10001:10001
EXPOSE 8787
ENTRYPOINT ["/deckline-relay"]
CMD ["serve", "--config", "/state/config.json"]
