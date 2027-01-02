"""적용하는 동안 바깥에서 회원 주소와 전체 건강을 5초마다 읽는다. 로그인하지 않은 요청이라 회원 주소는 401, DB까지 보는 전체 건강은 200이 정상이다.
사용: python -I -X utf8 watch_member.py   (적용을 보내기 전에 다른 창에서 켜고, 끝나면 Ctrl+C)
어느 한쪽이라도 두 번 이어서 정상이 아니면 알리고, 처음 정상이 아니던 시각에서 20초가 지나면 할 일을 알린다.
둘 다 정상이어야 "돌아옴"을 알린다. 순서는 two-step-deploy.md 4-5의 "회원 경로가 끊겼을 때"다."""
import concurrent.futures as c
import datetime as d
import sys
import time
import urllib.error
import urllib.request

BASE = 'https://api.boundary.invalid'
GOOD = (('/api/me', 401), ('/actuator/health', 200))
K = d.timezone(d.timedelta(hours=9))
WAIT = 20


def read(path):
    try:
        return urllib.request.urlopen(urllib.request.Request(BASE + path, headers={'User-Agent': 'release-check'}), timeout=4).status
    except urllib.error.HTTPError as e:
        return e.code
    except Exception as e:
        return type(e).__name__


def watch(rounds=None):
    wrong, told, alarms, count = [0, 0], False, 0, 0
    first = due = None
    pool = c.ThreadPoolExecutor(2)
    while rounds is None or count < rounds:
        began, at = time.monotonic(), d.datetime.now(K)
        seen, count, note = list(pool.map(read, [path for path, _ in GOOD])), count + 1, ''
        wrong = [0 if got == good else before + 1 for got, (_, good), before in zip(seen, GOOD, wrong)]
        if not any(wrong):
            if told:
                note = '돌아옴. %s부터 %d초' % (first.strftime('%H:%M:%S'), began - due + WAIT)
            first, told = None, False
        else:
            if first is None:
                first, due = at, began + WAIT
            if max(wrong) >= 2 and not told:
                told, alarms = True, alarms + 1
            if told:
                note = '\a회원 장애(%s). 처음 정상 아님 %s, ' % ('응답 없음' if wrong[0] else '응답은 하나 DB까지 본 전체 건강이 정상 아님', first.strftime('%H:%M:%S'))
                note += '%d초 지남: 지금 start_member.py <적용 중인 SHA>를 돌린다' % WAIT if began >= due else '%s까지 저절로 돌아오는지 본다' % (first + d.timedelta(seconds=WAIT)).strftime('%H:%M:%S')
        print(at.strftime('%H:%M:%S'), *seen, note, flush=True)
        time.sleep(max(0, 5 - (time.monotonic() - began)))
    return alarms


if __name__ == '__main__':
    try:
        watch()
    except KeyboardInterrupt:
        sys.exit(0)
