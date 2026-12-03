"""Offline export and verification of a minimal pilot hosting ZIP candidate.

No extraction, installation, SQL execution, network or activation. The archive
contains reviewed source code only, not a Python environment or private state.
The caller must obtain the archive hash independently from a reviewed build.
"""
import argparse
import hashlib
import hmac
import io
import json
import os
from pathlib import Path
import re
import stat
import zipfile

from pilot_host_unit import render_unit, UNIT_NAME

SOURCE=Path(__file__).resolve().parent
MODULES=tuple(sorted((
    'cloud_pilot_bootstrap','cloud_pilot_child','cloud_pilot_connection',
    'cloud_pilot_health','cloud_pilot_launch','cloud_pilot_listener','cloud_pilot_plan',
    'cloud_pilot_runtime','cloud_pilot_supervisor','fence_gateway','fence_host',
    'fence_http_boundary','fence_https_ingress','fence_service','fence_tls_admission',
    'jwks_https','jwt_verifier','pilot_catalog_review','pilot_certificate',
    'pilot_execution_candidate','pilot_privilege_inventory','pilot_privilege_review',
    'pilot_startup_review','pilot_tls_trust','revocation_journal',
)))
FILES=tuple('server/'+name+'.py' for name in MODULES)+(UNIT_NAME,)
MAX_FILE=512*1024
MAX_ARCHIVE=4*1024*1024
FORMAT='altamam-pilot-host-bundle-v1'


def digest(data):
    return hashlib.sha256(data).hexdigest()


def canonical(value):
    return (json.dumps(value,sort_keys=True,ensure_ascii=True,separators=(',',':'))+'\n').encode('ascii')


def read_source(directory_fd,name):
    fd=os.open(name,os.O_RDONLY|os.O_NOFOLLOW|os.O_NONBLOCK|os.O_CLOEXEC,dir_fd=directory_fd)
    try:
        info=os.fstat(fd)
        if not stat.S_ISREG(info.st_mode) or info.st_nlink!=1 or not 0<info.st_size<=MAX_FILE:
            raise ValueError('invalid source file')
        with os.fdopen(fd,'rb',closefd=False) as stream:
            data=stream.read(MAX_FILE+1)
        if len(data)!=info.st_size or len(data)>MAX_FILE:
            raise ValueError('source size mismatch')
        return data
    finally:
        os.close(fd)


def manifest(project_ref,files):
    return dict(format=FORMAT,project_ref=project_ref,deployment_authorized=False,
                dependencies_included=False,private_state_included=False,
                files=[dict(path=name,bytes=len(files[name]),sha256=digest(files[name]))
                       for name in sorted(files)])


def build(project_ref, *, source=SOURCE):
    unit=render_unit(project_ref).encode('utf-8')
    path=Path(source)
    if not path.is_absolute() or path!=path.resolve(strict=True):
        raise ValueError('canonical source required')
    fd=os.open(path,os.O_RDONLY|os.O_DIRECTORY|os.O_NOFOLLOW|os.O_CLOEXEC)
    try:
        files={'server/'+name+'.py':read_source(fd,name+'.py') for name in MODULES}
    finally:
        os.close(fd)
    files[UNIT_NAME]=unit
    files['manifest.json']=canonical(manifest(project_ref,files))
    if sum(map(len,files.values()))>MAX_ARCHIVE:
        raise ValueError('archive budget exceeded')
    buffer=io.BytesIO()
    with zipfile.ZipFile(buffer,'w',compression=zipfile.ZIP_STORED) as archive:
        for name in sorted(files):
            info=zipfile.ZipInfo(name,date_time=(1980,1,1,0,0,0))
            info.create_system=3
            info.external_attr=(stat.S_IFREG|0o644)<<16
            archive.writestr(info,files[name])
    result=buffer.getvalue()
    verify(result,expected_sha256=digest(result),project_ref=project_ref)
    return result


def verify(data, *, expected_sha256, project_ref):
    unit=render_unit(project_ref).encode('utf-8')
    if (type(data) is not bytes or not 0<len(data)<=MAX_ARCHIVE or
        type(expected_sha256) is not str or not re.fullmatch(r'[0-9a-f]{64}',expected_sha256) or
        not hmac.compare_digest(digest(data),expected_sha256)):
        raise ValueError('archive digest rejected')
    with zipfile.ZipFile(io.BytesIO(data),'r') as archive:
        members=archive.infolist()
        if sorted(info.filename for info in members)!=sorted((*FILES,'manifest.json')):
            raise ValueError('unexpected or duplicate archive member')
        if sum(info.file_size for info in members)>MAX_ARCHIVE:
            raise ValueError('archive budget exceeded')
        files={}
        for info in members:
            if (info.compress_type!=zipfile.ZIP_STORED or info.flag_bits&1 or
                info.create_system!=3 or info.external_attr>>16!=(stat.S_IFREG|0o644) or
                not 0<info.file_size<=MAX_FILE or info.compress_size!=info.file_size):
                raise ValueError('invalid archive member')
            files[info.filename]=archive.read(info)
        evidence=files.pop('manifest.json')
        if files[UNIT_NAME]!=unit or evidence!=canonical(manifest(project_ref,files)):
            raise ValueError('manifest or project mismatch')
    return digest(data)


def export(output, *, project_ref):
    target=Path(output)
    if (not target.is_absolute() or target.parent!=target.parent.resolve(strict=True)
        or target.suffix!='.zip' or target.is_relative_to(SOURCE.parent)):
        raise ValueError('fresh absolute ZIP path outside repository required')
    data=build(project_ref)
    # Only create a new file, never follow or overwrite an existing path.
    fd=os.open(target,os.O_WRONLY|os.O_CREAT|os.O_EXCL|os.O_NOFOLLOW|os.O_CLOEXEC,0o600)
    try:
        with os.fdopen(fd,'wb') as stream:
            stream.write(data)
            stream.flush()
            os.fsync(stream.fileno())
    except BaseException:
        target.unlink()
        raise
    return digest(data)


def verify_file(path, *, expected_sha256, project_ref):
    """Read a bounded regular ZIP from a trusted directory; never extract it."""
    target=Path(path)
    if (not target.is_absolute() or target.suffix!='.zip' or
        target.parent!=target.parent.resolve(strict=True)):
        raise ValueError('canonical absolute ZIP path required')
    directory=os.open(target.parent,os.O_RDONLY|os.O_DIRECTORY|os.O_NOFOLLOW|os.O_CLOEXEC)
    try:
        fd=os.open(target.name,os.O_RDONLY|os.O_NOFOLLOW|os.O_NONBLOCK|os.O_CLOEXEC,dir_fd=directory)
        try:
            before=os.fstat(fd)
            if (not stat.S_ISREG(before.st_mode) or before.st_nlink!=1 or
                not 0<before.st_size<=MAX_ARCHIVE):
                raise ValueError('invalid archive file')
            with os.fdopen(fd,'rb',closefd=False) as stream:
                data=stream.read(MAX_ARCHIVE+1)
            after=os.fstat(fd)
            if (len(data)!=before.st_size or
                (before.st_size,before.st_mtime_ns,before.st_ctime_ns)!=
                (after.st_size,after.st_mtime_ns,after.st_ctime_ns)):
                raise ValueError('archive changed during read')
        finally:
            os.close(fd)
    finally:
        os.close(directory)
    return verify(data,expected_sha256=expected_sha256,project_ref=project_ref)


def main(argv=None):
    parser=argparse.ArgumentParser(description='Offline pilot hosting ZIP export or verification; no installation')
    parser.add_argument('--project-ref',required=True)
    mode=parser.add_mutually_exclusive_group(required=True)
    mode.add_argument('--output')
    mode.add_argument('--verify')
    parser.add_argument('--expected-sha256')
    args=parser.parse_args(argv)
    if (args.verify is not None)!=(args.expected_sha256 is not None):
        parser.error('--expected-sha256 is required only with --verify')
    try:
        if args.verify is not None:
            checksum=verify_file(args.verify,expected_sha256=args.expected_sha256,project_ref=args.project_ref)
            print('PILOT_HOST_BUNDLE_VERIFIED_SHA256='+checksum)
            return 0
        checksum=export(args.output,project_ref=args.project_ref)
    except Exception:
        print('PILOT_HOST_BUNDLE_REJECTED')
        return 1
    print('PILOT_HOST_BUNDLE_SHA256='+checksum)
    return 0


if __name__=='__main__':
    raise SystemExit(main())
