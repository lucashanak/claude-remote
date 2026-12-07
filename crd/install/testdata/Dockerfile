# Container with a real systemd 252 user manager for the end-to-end check of crd/install/crd-install.sh
# (docs/crd.md "Installer"). Build context: this directory. Build with network, run without:
#   docker build -t crd-install-sd252 crd/install/testdata
#   docker run -d --privileged --cgroupns=private --tmpfs /run --tmpfs /run/lock --network none crd-install-sd252
# (PID 1 needs --privileged, davka-B1/systemd252-overeni.md). User "user" (uid 1000) lingers, so its manager
# starts at boot; the restore unit (a byte copy of the box's) with a stub script that starts a private server
# with two sessions is wanted by default.target, as on the box.
FROM debian:12@sha256:1d04200c2ece1d4d75a2a6f8e11ebce7d86a2ae28b34bb2c9cbb3ee9f4953e75
RUN apt-get update \
 && apt-get install -y --no-install-recommends systemd systemd-sysv dbus dbus-user-session libpam-systemd \
      bash curl tmux procps ca-certificates util-linux openssl \
 && rm -rf /var/lib/apt/lists/*
RUN for u in getty@.service console-getty.service systemd-timesyncd.service systemd-udevd.service \
      systemd-udevd-control.socket systemd-udevd-kernel.socket; do ln -sf /dev/null /etc/systemd/system/$u; done \
 && mkdir -p /var/log/journal /var/lib/systemd/linger \
 && useradd -m -u 1000 -s /bin/bash user \
 && touch /var/lib/systemd/linger/user
COPY --chown=user:user claude-remote-restore.service /home/user/.config/systemd/user/claude-remote-restore.service
RUN mkdir -p /home/user/.config/systemd/user/default.target.wants /home/user/.claude-remote \
 && ln -s /home/user/.config/systemd/user/claude-remote-restore.service \
      /home/user/.config/systemd/user/default.target.wants/claude-remote-restore.service \
 && printf '#!/bin/bash\ntmux new-session -d -s s1 "sleep infinity" && tmux new-session -d -s s2 "sleep infinity"\n' \
      > /home/user/.claude-remote/restore.sh \
 && chmod 755 /home/user/.claude-remote/restore.sh \
 && chown -R user:user /home/user
STOPSIGNAL SIGRTMIN+3
CMD ["/sbin/init"]
