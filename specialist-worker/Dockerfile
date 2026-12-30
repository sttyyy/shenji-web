FROM python:3.12.13-slim-trixie

RUN sed -i 's|http://deb.debian.org|https://deb.debian.org|g' /etc/apt/sources.list.d/debian.sources \
 && rm -f /etc/apt/apt.conf.d/docker-clean
RUN --mount=type=cache,target=/var/cache/apt,sharing=locked \
    --mount=type=cache,target=/var/lib/apt/lists,sharing=locked \
    apt-get -o Acquire::Retries=4 update \
 && apt-get -o Acquire::Retries=4 -o Acquire::https::Timeout=30 install -y --no-install-recommends \
    ca-certificates curl unzip fonts-noto-cjk libreoffice-writer \
    ffmpeg poppler-utils tesseract-ocr tesseract-ocr-eng tesseract-ocr-chi-sim
RUN pip install --no-cache-dir ezdxf==1.4.3 shapely==2.1.2 pyproj==3.7.1 vosk==0.3.45

RUN mkdir -p /models \
 && for model in vosk-model-small-cn-0.22 vosk-model-small-en-us-0.15; do \
      curl -fSL --retry 3 --max-time 240 "https://alphacephei.com/vosk/models/$model.zip" -o "/tmp/$model.zip" \
      && unzip -q "/tmp/$model.zip" -d /models \
      && rm "/tmp/$model.zip" || exit 1; \
    done

RUN pip install --no-cache-dir pillow==12.1.1

ENV HOME=/tmp PYTHONDONTWRITEBYTECODE=1 OMP_THREAD_LIMIT=1
WORKDIR /tmp
COPY worker.py /opt/shenji/worker.py
ENTRYPOINT ["python", "-I", "/opt/shenji/worker.py"]
