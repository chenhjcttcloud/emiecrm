#!/usr/bin/env python3
"""Keep verified recent daily dumps; only --apply removes older matching files.

Requires Python 3.6+ on Unix. This tool never traverses directories or follows
backup/checksum symlinks. Release backups and other files are outside its scope.
"""
import argparse
import datetime
import fcntl
import gzip
import hashlib
import json
import os
import re
import stat
import zlib


NAME = re.compile(r'^emiecrm_prod-([0-9]{8}-[0-9]{6})\.sql\.gz$')


def identity(value):
    return (value.st_dev, value.st_ino, value.st_size, value.st_mtime_ns)


def regular_info(directory_fd, name):
    info = os.stat(name, dir_fd=directory_fd, follow_symlinks=False)
    if not stat.S_ISREG(info.st_mode):
        raise ValueError('not a regular file')
    return info


def open_regular(directory_fd, name):
    descriptor = os.open(name, os.O_RDONLY | os.O_NOFOLLOW, dir_fd=directory_fd)
    try:
        info = os.fstat(descriptor)
        if not stat.S_ISREG(info.st_mode):
            raise ValueError('not a regular file')
        return os.fdopen(descriptor, 'rb'), identity(info)
    except Exception:
        os.close(descriptor)
        raise


def verify(directory_fd, name, expected):
    source, observed = open_regular(directory_fd, name)
    with source:
        if observed != expected:
            raise ValueError('backup changed during inventory')
        digest = hashlib.sha256()
        for block in iter(lambda: source.read(1048576), b''):
            digest.update(block)
        source.seek(0)
        size = 0
        with gzip.GzipFile(fileobj=source) as unpacked:
            for block in iter(lambda: unpacked.read(1048576), b''):
                size += len(block)
        if size == 0:
            raise ValueError('empty dump')
        if identity(os.fstat(source.fileno())) != expected:
            raise ValueError('backup changed during validation')
    checksum_name = name + '.sha256'
    checksum_identity = None
    try:
        checksum, checksum_identity = open_regular(directory_fd, checksum_name)
    except FileNotFoundError:
        checksum = None
    if checksum is not None:
        with checksum:
            value = checksum.read(4097)
            match = re.fullmatch(br'([a-fA-F0-9]{64})[ \t]+\*?([^\r\n]+)\n?', value)
            if (len(value) > 4096 or not match or os.path.basename(os.fsdecode(match.group(2))) != name
                    or match.group(1).decode('ascii').lower() != digest.hexdigest()
                    or identity(os.fstat(checksum.fileno())) != checksum_identity):
                raise ValueError('checksum mismatch or invalid checksum file')
    return {'name': name, 'identity': expected, 'checksumIdentity': checksum_identity}


def unchanged(directory_fd, record):
    if identity(regular_info(directory_fd, record['name'])) != record['identity']:
        return False
    checksum_name = record['name'] + '.sha256'
    try:
        checksum = identity(regular_info(directory_fd, checksum_name))
    except FileNotFoundError:
        checksum = None
    return checksum == record['checksumIdentity']


def prune(directory, keep=3, apply=False):
    if keep < 1:
        raise ValueError('keep must be at least one')
    directory_fd = os.open(directory, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW)
    lock_fd = None
    result = {'directory': os.path.abspath(directory), 'keep': keep, 'apply': apply,
              'retained': [], 'eligible': [], 'deleted': [], 'bytesDeleted': 0, 'skipped': []}
    try:
        lock_fd = os.open('.daily-retention.lock', os.O_RDWR | os.O_CREAT | os.O_NOFOLLOW,
                          0o600, dir_fd=directory_fd)
        if not stat.S_ISREG(os.fstat(lock_fd).st_mode):
            raise ValueError('retention lock is not a regular file')
        try:
            fcntl.flock(lock_fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError:
            result['status'] = 'skipped_locked'
            return result
        candidates = {}
        for name in os.listdir(directory_fd):
            match = NAME.fullmatch(name)
            if not match:
                continue
            try:
                datetime.datetime.strptime(match.group(1), '%Y%m%d-%H%M%S')
                candidates[name] = identity(regular_info(directory_fd, name))
            except (OSError, ValueError) as error:
                result['skipped'].append({'name': name, 'reason': str(error)})
        retained = []
        for name in sorted(candidates, reverse=True):
            try:
                retained.append(verify(directory_fd, name, candidates[name]))
            except (OSError, EOFError, ValueError, zlib.error) as error:
                result['skipped'].append({'name': name, 'reason': str(error)})
                continue
            if len(retained) == keep:
                break
        result['retained'] = [item['name'] for item in retained]
        if len(retained) < keep:
            result['status'] = 'insufficient_valid_backups'
            return result
        cutoff = retained[-1]['name']
        targets = []
        for name in sorted(candidates):
            if name >= cutoff:
                continue
            try:
                checksum = name + '.sha256'
                try:
                    checksum_identity = identity(regular_info(directory_fd, checksum))
                except FileNotFoundError:
                    checksum_identity = None
                record = {'name': name, 'identity': candidates[name], 'checksumIdentity': checksum_identity}
                if not unchanged(directory_fd, record):
                    raise ValueError('backup changed during inventory')
                targets.append(record)
            except (OSError, ValueError) as error:
                result['skipped'].append({'name': name, 'reason': str(error)})
        result['eligible'] = [item['name'] for item in targets]
        if apply:
            if not all(unchanged(directory_fd, item) for item in retained + targets):
                raise ValueError('backup files changed after validation; no cleanup performed')
            for item in targets:
                os.unlink(item['name'], dir_fd=directory_fd)
                result['bytesDeleted'] += item['identity'][2]
                if item['checksumIdentity'] is not None:
                    os.unlink(item['name'] + '.sha256', dir_fd=directory_fd)
                    result['bytesDeleted'] += item['checksumIdentity'][2]
                result['deleted'].append(item['name'])
        result['status'] = 'complete' if apply else 'dry_run'
        return result
    finally:
        if lock_fd is not None:
            os.close(lock_fd)
        os.close(directory_fd)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--directory', required=True)
    parser.add_argument('--keep', type=int, default=3)
    parser.add_argument('--apply', action='store_true')
    args = parser.parse_args()
    try:
        print(json.dumps(prune(args.directory, args.keep, args.apply), ensure_ascii=False))
    except (OSError, ValueError) as error:
        parser.exit(1, 'Daily backup cleanup stopped: ' + str(error) + '\n')


if __name__ == '__main__':
    main()
