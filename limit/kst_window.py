left, calls = 99, []
def require(minutes):
    global left
    calls.append(minutes)
    left -= 1
    if left < 0:
        raise SystemExit('REFUSED: production change window is closed')
