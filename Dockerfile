############################################################
# build
############################################################
FROM ossrs/srs:ubuntu20 AS build

COPY . /tmp/signaling
RUN cd /tmp/signaling && make
RUN cp /tmp/signaling/objs/signaling /usr/local/bin/signaling
RUN cp -R /tmp/signaling/www /usr/local/

############################################################
# dist
############################################################
FROM ubuntu:focal AS dist

# HTTP / WebSocket Signaling Port
EXPOSE 1989
# SRS binary, config files and srs-console.
COPY --from=build /usr/local/bin/signaling /usr/local/bin/
COPY --from=build /usr/local/www /usr/local/www

WORKDIR /usr/local
CMD ["./bin/signaling", "-listen", "1989", "-root", "./www"]