#!/usr/bin/env python3
"""Trades over HTTP until it receives SIGTERM, then finishes the orders in progress.

An order without a clear answer is sent again with the same client order ID, as a real client should do, until the API
confirms it. Writes one line for each confirmed order: client|client order ID|order ID.

Usage: load.py <output file> <random seed>
"""
import http.client
import json
import random
import signal
import sys
import threading
import time

TRADERS, SYMBOLS = 8, 4
output = open(sys.argv[1], "w")
seed = sys.argv[2]
stop = threading.Event()
lock = threading.Lock()
retries = 0
errors = []


class Client:
    connection = None

    def post(self, path, body, accepted):
        global retries
        while True:
            try:
                if self.connection is None:
                    self.connection = http.client.HTTPConnection("localhost", 8080, timeout=15)
                self.connection.request("POST", "/api/v1/" + path, json.dumps(body), {"Content-Type": "application/json"})
                response = self.connection.getresponse()
                answer = response.read()
                if response.status in accepted:
                    return json.loads(answer)
                if response.status < 500:
                    raise RuntimeError(f"unexpected {response.status}: {answer!r}")
            except (OSError, http.client.HTTPException):
                self.connection = None
            with lock:
                retries += 1
            time.sleep(0.2)


def trade(number):
    try:
        client, choose, sequence = Client(), random.Random(f"{seed}-{number}"), 0
        while not stop.is_set():
            sequence += 1
            order = {"clientId": f"trader-{number}", "clientOrderId": str(sequence), "symbol": f"LOAD{choose.randrange(SYMBOLS)}",
                     "side": choose.choice(["BUY", "SELL"]), "orderType": "LIMIT", "quantity": choose.randint(1, 5),
                     "limitPrice": 100 + choose.randint(-1, 1)}
            answer = client.post("orders", order, (200, 201))
            with lock:
                output.write(f"{order['clientId']}|{order['clientOrderId']}|{answer['id']}\n")
    except Exception as error:  # a wrong answer must fail the test, not silently stop one trader
        errors.append(f"trader {number}: {error}")


signal.signal(signal.SIGTERM, lambda *_: stop.set())
for i in range(SYMBOLS):
    # 409 means that an attempt without an answer had in fact created the instrument.
    Client().post("instruments", {"symbol": f"LOAD{i}", "name": "Load", "assetType": "EQUITY", "currency": "USD", "tickSize": 0.01}, (201, 409))
threads = [threading.Thread(target=trade, args=(number,)) for number in range(TRADERS)]
for thread in threads:
    thread.start()
for thread in threads:
    while thread.is_alive():
        thread.join(0.5)
output.close()
print(f"requests sent again: {retries}")
if errors:
    sys.exit("\n".join(errors))
