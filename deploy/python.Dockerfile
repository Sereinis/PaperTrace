FROM python:3.12-slim-bookworm
ENV PYTHONDONTWRITEBYTECODE=1 PYTHONUNBUFFERED=1
WORKDIR /app
COPY requirements.txt ./
RUN pip install --no-cache-dir -r requirements.txt \
    && groupadd --gid 10001 papertrace \
    && useradd --uid 10001 --gid 10001 --no-create-home papertrace \
    && mkdir -p /var/lib/papertrace \
    && chown 10001:10001 /var/lib/papertrace
COPY papertrace/ ./papertrace/
USER 10001:10001
CMD ["python", "-m", "papertrace.service_cli", "--library-dir", "/var/lib/papertrace", "--host", "127.0.0.1", "--port", "8765"]
