FROM docker:29.10.1-cli-alpine3.24
RUN apk --no-cache upgrade && apk add --no-cache python3 tzdata
COPY scripts/scheduled-update.py /opt/compass/scheduled-update.py
ENV PYTHONUNBUFFERED=1 \
    COMPASS_REPOSITORY=/workspace \
    COMPASS_UPDATE_STATE=/state
ENTRYPOINT ["python3", "/opt/compass/scheduled-update.py"]
CMD ["serve"]
