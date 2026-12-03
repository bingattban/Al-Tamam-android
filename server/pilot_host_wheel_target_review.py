"""Offline cross-review of wheel filenames and an independently approved target.

Only checks pinned review documents, exact distribution versions and tag
intersection. Does not generate target tags, parse wheel contents, resolve
dependencies, install packages, or establish actual host compatibility.
"""
import argparse
import hashlib
import hmac
import itertools
import json
import re

from pilot_host_dependency_review import canonical, normalized_name, read_approval, REQUIRED, MAX_APPROVAL
from pilot_host_wheelhouse_review import parse_approval, unique, WHEEL_NAME

FORMAT = 'altamam-pilot-wheel-target-review-v1'
MAX_TAGS = 1024
MAX_TAG_EXPANSION = 4096
TAG = re.compile(r'[a-z0-9_]+-[a-z0-9_]+-[a-z0-9_]+')


def parse_target(data, expected_sha256):
    if (type(data) is not bytes or not 0 < len(data) <= MAX_APPROVAL or
        type(expected_sha256) is not str or not re.fullmatch(r'[0-9a-f]{64}', expected_sha256) or
        not hmac.compare_digest(hashlib.sha256(data).hexdigest(), expected_sha256)):
        raise ValueError('target approval digest rejected')
    target = json.loads(data, object_pairs_hook=unique)
    if (type(target) is not dict or target.keys() != {'format', 'distributions', 'tags'} or
        target['format'] != FORMAT or canonical(target) != data):
        raise ValueError('invalid target approval')
    distributions = target['distributions']
    if type(distributions) is not dict or not 0 < len(distributions) <= 128:
        raise ValueError('invalid target distributions')
    for name, version in distributions.items():
        if (name != normalized_name(name) or type(version) is not str or
            not re.fullmatch(r'[A-Za-z0-9_.!+]{1,128}', version)):
            raise ValueError('invalid target version')
    if not REQUIRED <= distributions.keys():
        raise ValueError('missing required dependency')
    tags = target['tags']
    if (type(tags) is not list or not 0 < len(tags) <= MAX_TAGS or
        any(type(tag) is not str or len(tag) > 128 or not TAG.fullmatch(tag) for tag in tags) or
        tags != sorted(set(tags))):
        raise ValueError('invalid target tags')
    return target


def wheel_tags(filename):
    fields = filename[:-4].rsplit('-', 3)
    groups = [part.lower().split('.') for part in fields[1:]]
    count = 1
    for group in groups:
        if len(group) != len(set(group)) or any(not item for item in group):
            raise ValueError('invalid compressed wheel tags')
        count *= len(group)
    if count > MAX_TAG_EXPANSION:
        raise ValueError('wheel tag budget exceeded')
    return {'-'.join(parts) for parts in itertools.product(*groups)}


def verify(wheel_approval, wheel_sha256, target_approval, target_sha256):
    wheels = parse_approval(wheel_approval, wheel_sha256)
    target = parse_target(target_approval, target_sha256)
    expected = target['distributions']
    tags = set(target['tags'])
    observed = {}
    for filename in wheels:
        match = WHEEL_NAME.fullmatch(filename)
        name = normalized_name(match.group(1))
        version = match.group(2)
        if not wheel_tags(filename) & tags:
            raise ValueError('wheel filename tag incompatible with approved target')
        observed[name] = version
    if observed != expected:
        raise ValueError('wheel versions differ from approved target')
    return len(observed)


def main(argv=None):
    parser = argparse.ArgumentParser(description='Offline wheel target review; no installation')
    parser.add_argument('--wheel-approval', required=True)
    parser.add_argument('--wheel-sha256', required=True)
    parser.add_argument('--target-approval', required=True)
    parser.add_argument('--target-sha256', required=True)
    args = parser.parse_args(argv)
    try:
        verify(read_approval(args.wheel_approval), args.wheel_sha256,
               read_approval(args.target_approval), args.target_sha256)
    except Exception:
        print('PILOT_WHEEL_TARGET_REVIEW_REJECTED')
        return 1
    print('PILOT_WHEEL_TARGET_TAGS_MATCH; HOST_COMPATIBILITY_AND_INSTALLATION_NOT_VERIFIED')
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
