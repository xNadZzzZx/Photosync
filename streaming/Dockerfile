FROM python:3.12-slim-bookworm
RUN apt-get update && apt-get install -y --no-install-recommends ffmpeg tzdata && rm -rf /var/lib/apt/lists/*
COPY worker.py /worker.py
ENTRYPOINT ["python", "-B", "-u", "/worker.py"]
