FROM python:3.12-slim

WORKDIR /app

RUN apt-get update \
    && apt-get upgrade -y \
    && rm -rf /var/lib/apt/lists/*

COPY requirements.txt .
RUN pip install --no-cache-dir -r requirements.txt

COPY gying_crawler.py .
COPY poster_files.py .
COPY service_activity.py .
RUN useradd --uid 10001 --create-home gying && chown -R gying:gying /app
ENV PYTHONDONTWRITEBYTECODE=1 PYTHONUNBUFFERED=1 MALLOC_ARENA_MAX=2 MALLOC_TRIM_THRESHOLD_=131072 MALLOC_MMAP_THRESHOLD_=131072
USER gying

EXPOSE 8091

CMD ["python", "gying_crawler.py", "serve"]
