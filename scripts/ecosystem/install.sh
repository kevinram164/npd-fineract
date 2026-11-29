#!/usr/bin/env bash
# Cài Fineract ecosystem runner (song song npd-ecosystem banking).
#   sudo bash install.sh
#   ECOSYSTEM_ROOT=/other/path sudo bash install.sh
set -euo pipefail

ROOT="${ECOSYSTEM_ROOT:-/home/sysadmin/npd-fineract-ecosystem}"
REPO_SCRIPTS="$(cd "$(dirname "$0")" && pwd)"
RUN_USER="${ECOSYSTEM_USER:-sysadmin}"

echo "==> Install dir: ${ROOT}"
mkdir -p "${ROOT}/bin" "${ROOT}/data" "${ROOT}/logs"

for f in common.py job_seed.py job_volume_txn.py job_bpm_onboard.py job_bpm_loan.py; do
  cp -f "${REPO_SCRIPTS}/${f}" "${ROOT}/bin/${f}"
done

if [[ ! -f "${ROOT}/.env" ]]; then
  cp "${REPO_SCRIPTS}/config.env.example" "${ROOT}/.env"
  sed -i "s|^DATA_DIR=.*|DATA_DIR=${ROOT}/data|" "${ROOT}/.env"
  sed -i "s|^LOG_DIR=.*|LOG_DIR=${ROOT}/logs|" "${ROOT}/.env"
  echo "Created ${ROOT}/.env — chỉnh FINERACT_URL / USER / PASSWORD / CURRENCY"
else
  echo "Keep existing ${ROOT}/.env"
fi

if [[ ! -x "${ROOT}/venv/bin/python" ]] || [[ ! -e "${ROOT}/venv/bin/pip" && ! -e "${ROOT}/venv/bin/pip3" ]]; then
  echo "==> (Re)create venv at ${ROOT}/venv"
  rm -rf "${ROOT}/venv"
  if ! python3 -m venv "${ROOT}/venv"; then
    echo "FAIL: python3 -m venv — cài: apt install -y python3-venv python3-pip"
    exit 1
  fi
fi
PY="${ROOT}/venv/bin/python"
"$PY" -m ensurepip --upgrade 2>/dev/null || true
"$PY" -m pip install -q --upgrade pip
"$PY" -m pip install -q -r "${REPO_SCRIPTS}/requirements.txt"

cat > "${ROOT}/bin/run-job.sh" <<EOF
#!/usr/bin/env bash
set -euo pipefail
ROOT="${ROOT}"
export FINERACT_ECO_ENV="\${FINERACT_ECO_ENV:-\$ROOT/.env}"
JOB="\${1:?job name: seed|volume|bpm-onboard|bpm-loan}"
LOG_DIR="\$ROOT/logs"
mkdir -p "\$LOG_DIR"
# 1 file / job / ngày (append) — tránh volume tạo ~1440 file/ngày → tail EMFILE
DAY="\$(date +%Y%m%d)"
case "\$JOB" in
  seed)        PY=job_seed.py ;;
  volume)      PY=job_volume_txn.py ;;
  bpm-onboard) PY=job_bpm_onboard.py ;;
  bpm-loan)    PY=job_bpm_loan.py ;;
  *) echo "unknown job: \$JOB"; exit 2 ;;
esac
exec >>"\${LOG_DIR}/\${JOB}-\${DAY}.log" 2>&1
echo "==== \$(date -Is) start \${JOB} ===="
cd "\$ROOT"
set -a
# shellcheck disable=SC1091
source "\$FINERACT_ECO_ENV"
set +a
set +e
"\${ROOT}/venv/bin/python" "\${ROOT}/bin/\${PY}"
rc=\$?
set -e
echo "==== \$(date -Is) end \${JOB} rc=\${rc} ===="
exit "\$rc"
EOF
chmod +x "${ROOT}/bin/run-job.sh"

# Log retention + dọn format cũ volume-YYYYMMDD-HHMMSS.log (1 file/phút)
LOG_RETENTION_DAYS="${LOG_RETENTION_DAYS:-7}"
cat > "${ROOT}/bin/cleanup-logs.sh" <<EOF
#!/usr/bin/env bash
set -euo pipefail
LOG_DIR="${ROOT}/logs"
DAYS="${LOG_RETENTION_DAYS}"
mkdir -p "\$LOG_DIR"
# Format cũ: *-YYYYMMDD-HHMMSS.log → xóa sau 1 ngày (quá nhiều inode)
old_min=\$(find "\$LOG_DIR" -type f -name '*-????????-??????.log' -mtime +0 -print -delete 2>/dev/null | wc -l)
# File theo ngày / gzip: giữ DAYS ngày
deleted=\$(find "\$LOG_DIR" -type f \\( -name '*.log' -o -name '*.log.gz' \\) -mtime +"\$DAYS" -print -delete 2>/dev/null | wc -l)
echo "\$(date -Is) cleanup-logs: removed minute-logs=\$old_min day-logs=\$deleted (retention \${DAYS}d) in \$LOG_DIR"
EOF
chmod +x "${ROOT}/bin/cleanup-logs.sh"

write_root_file() {
  # $1=path, stdin=content — dùng sudo nếu không phải root
  local path="$1"
  if [[ "$(id -u)" -eq 0 ]]; then
    cat > "${path}"
    chmod 644 "${path}"
  elif command -v sudo >/dev/null 2>&1; then
    sudo tee "${path}" >/dev/null
    sudo chmod 644 "${path}"
  else
    echo "WARN: skip ${path} (need root/sudo)"
    return 1
  fi
}

# logrotate: nén file còn lại nếu ai đó đổi sang append cùng tên (phòng xa)
LOGROTATE_FILE=/etc/logrotate.d/npd-fineract-ecosystem
if write_root_file "${LOGROTATE_FILE}" <<EOF
${ROOT}/logs/*.log {
    daily
    rotate ${LOG_RETENTION_DAYS}
    missingok
    notifempty
    compress
    delaycompress
    copytruncate
    dateext
    maxage ${LOG_RETENTION_DAYS}
}
EOF
then
  echo "logrotate: ${LOGROTATE_FILE}"
else
  echo "WARN: logrotate chưa cài — chạy lại: sudo bash $0"
fi

if id "${RUN_USER}" &>/dev/null; then
  if [[ "$(id -u)" -eq 0 ]]; then
    chown -R "${RUN_USER}:${RUN_USER}" "${ROOT}"
  else
    sudo chown -R "${RUN_USER}:${RUN_USER}" "${ROOT}" 2>/dev/null || true
  fi
fi

CRON_FILE=/etc/cron.d/npd-fineract-ecosystem
# PAUSE_VOLUME=1 → comment dòng volume (dùng khi đang debug API)
VOLUME_LINE="* * * * * ${RUN_USER} ${ROOT}/bin/run-job.sh volume"
if [[ "${PAUSE_VOLUME:-0}" == "1" ]]; then
  VOLUME_LINE="# PAUSED: ${VOLUME_LINE}"
fi

if write_root_file "${CRON_FILE}" <<EOF
# NPD Fineract ecosystem — Instana V1–V3 / B1–B3 (${ROOT})
SHELL=/bin/bash
PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin
MAILTO=""

# Seed bổ sung — Chủ nhật 04:00 (sau banking seed 03:00)
0 4 * * 0 ${RUN_USER} ${ROOT}/bin/run-job.sh seed

# Volume transfer/deposit/withdraw — mỗi phút (~theo giây trong job)
${VOLUME_LINE}

# BPM onboard — mỗi 5 phút
*/5 * * * * ${RUN_USER} ${ROOT}/bin/run-job.sh bpm-onboard

# BPM loan originate + repay — mỗi 5 phút (lệch :02)
2-57/5 * * * * ${RUN_USER} ${ROOT}/bin/run-job.sh bpm-loan

# Dọn log (hourly): format cũ 1-file/phút + retention ${LOG_RETENTION_DAYS}d
5 * * * * ${RUN_USER} ${ROOT}/bin/cleanup-logs.sh >${ROOT}/logs/cleanup-last.txt 2>&1
EOF
then
  echo "cron: ${CRON_FILE}"
  if command -v systemctl >/dev/null 2>&1; then
    sudo systemctl enable cron 2>/dev/null || sudo systemctl enable crond 2>/dev/null || true
    sudo systemctl start cron 2>/dev/null || sudo systemctl start crond 2>/dev/null || true
  fi
else
  echo "WARN: cron chưa cài — chạy lại: sudo PAUSE_VOLUME=1 bash $0"
fi

# Chạy cleanup một lần ngay (dọn sẵn nếu đã đầy)
"${ROOT}/bin/cleanup-logs.sh" || true

echo
echo "==== crontab ===="
if [[ -f "${CRON_FILE}" ]]; then cat "${CRON_FILE}"; else echo "(chưa có ${CRON_FILE})"; fi
echo "========================"
echo "scripts:   ${ROOT}/bin/*.py (đây mới là bản chạy)"
echo "cleanup:   ${ROOT}/bin/cleanup-logs.sh"
echo
echo "OK. Tiếp theo:"
echo "  1. vi ${ROOT}/.env"
echo "  2. ${ROOT}/bin/run-job.sh seed          # lần đầu bắt buộc"
echo "  3. ${ROOT}/bin/run-job.sh volume       # chạy tay (không dùng python/.venv)"
echo "  4. PAUSE_VOLUME=1 sudo bash scripts/ecosystem/install.sh  # tạm tắt volume cron"
echo "  5. tail -f ${ROOT}/logs/volume-\$(date +%Y%m%d).log"
