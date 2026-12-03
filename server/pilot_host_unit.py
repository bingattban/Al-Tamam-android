"""Render a candidate systemd unit for independent host review.

No file installation, service-manager invocation, account creation, deployment,
automatic restart or network access. The unit is for one explicitly approved
project on a dedicated Linux host; review paths, OS, dependencies and evidence.
"""
import argparse
import re

CODE='/opt/altamam-pilot'
STATE='/var/lib/altamam-pilot'
USER='altamam-pilot'
UNIT_NAME='altamam-pilot.service'


def render_unit(project_ref):
    if type(project_ref) is not str or not re.fullmatch(r'[a-z0-9]{20}',project_ref):
        raise ValueError('invalid approved project reference')
    # Fixed paths and user; only a validated project reference is interpolated.
    # No [Install] section: do not enable this single-host pilot at boot.
    return f"""# Candidate only. Independent host and database approval required.
[Unit]
Description=Al-Tamam reviewed cloud pilot
After=network-online.target
Wants=network-online.target

[Service]
Type=exec
User={USER}
Group={USER}
WorkingDirectory={CODE}
ExecStart={CODE}/venv/bin/python -I {CODE}/server/cloud_pilot_launch.py run-reviewed {STATE} {project_ref}
Environment=LANG=C.UTF-8 LC_ALL=C.UTF-8
UMask=0077
StateDirectory=altamam-pilot
StateDirectoryMode=0700
Restart=no
# SIGTERM reaches the supervisor first; final SIGKILL covers the whole cgroup.
KillMode=mixed
KillSignal=SIGTERM
SendSIGKILL=yes
TimeoutStopSec=40s
NoNewPrivileges=yes
CapabilityBoundingSet=
AmbientCapabilities=
ProtectSystem=strict
ProtectHome=yes
ReadWritePaths={STATE}
PrivateTmp=yes
PrivateDevices=yes
ProtectKernelTunables=yes
ProtectKernelModules=yes
ProtectKernelLogs=yes
ProtectControlGroups=yes
ProtectClock=yes
RestrictSUIDSGID=yes
RestrictNamespaces=yes
LockPersonality=yes
SystemCallArchitectures=native
RestrictAddressFamilies=AF_UNIX AF_INET AF_INET6
TasksMax=64
LimitNOFILE=1024
StandardInput=null
StandardOutput=journal
StandardError=journal
"""


def main(argv=None):
    parser=argparse.ArgumentParser(description='Print a candidate systemd unit; never install or start it')
    parser.add_argument('--project-ref',required=True)
    args=parser.parse_args(argv)
    try:
        text=render_unit(args.project_ref)
    except ValueError:
        parser.error('invalid approved project reference')
    print(text,end='')
    return 0


if __name__=='__main__':
    raise SystemExit(main())
