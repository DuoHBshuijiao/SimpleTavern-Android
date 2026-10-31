"""A local OpenAI-compatible chat endpoint for testing the stage against the real backend path, no key needed.

Streams a long reasoning_content chain, then the reply, at about TPS characters a second, as a thinking model
does. Run on the PC and forward it to the emulator:  adb reverse tcp:8765 tcp:8765, then a preset with base URL
http://127.0.0.1:8765 and any key. Usage: python server.py [--tps 200] [--port 8765]
"""
import argparse
import json
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

REASONING = ("用户这句话很短，先判断语气：像是试探，也像是随口一问。角色此刻刚收完摊，手上还沾着面粉，"
             "回答不宜太长，但要留一个钩子让对话继续。先写动作，再写一句话，最后用环境收尾。"
             "注意不要替用户做决定，也不要复述设定。") * 8
REPLY = ("他把最后一笼包子挪到靠窗的位置，抬头看了你一眼。\n\n"
         "“这么晚还没吃？”他擦了擦手，从蒸笼底下摸出两个还冒着热气的，“趁热，凉了皮就硬了。”\n\n"
         "窗外的路灯忽明忽暗，**有只猫蹲在台阶上**，尾巴一下一下扫着落叶。\n\n"
         "> 有些话，留到明天再说也不迟。\n\n"
         "他没再问什么，只是把收音机的声音调小了一点。") * 2


class Handler(BaseHTTPRequestHandler):
    tps = 200

    def log_message(self, *a):
        pass

    def do_GET(self):
        if self.path.rstrip('/').endswith('/models'):
            body = json.dumps({"object": "list", "data": [{"id": "mock-think", "object": "model"}, {"id": "mock-fast", "object": "model"}]}).encode()
            self.send_response(200)
            self.send_header('Content-Type', 'application/json')
            self.send_header('Content-Length', str(len(body)))
            self.end_headers()
            self.wfile.write(body)
        else:
            self.send_error(404)

    def do_POST(self):
        req = json.loads(self.rfile.read(int(self.headers.get('Content-Length', 0))) or b'{}')
        model = req.get('model', 'mock-think')
        think = model != 'mock-fast' and req.get('reasoning_effort') != 'none'
        print(f"POST {self.path} model={model} effort={req.get('reasoning_effort')} stream={req.get('stream')} messages={len(req.get('messages', []))}", flush=True)
        if not req.get('stream'):
            body = json.dumps({"id": "mock", "object": "chat.completion", "model": model, "choices": [
                {"index": 0, "message": {"role": "assistant", "content": REPLY[:40]}, "finish_reason": "stop"}],
                "usage": {"prompt_tokens": 10, "completion_tokens": 10, "total_tokens": 20}}).encode()
            self.send_response(200)
            self.send_header('Content-Type', 'application/json')
            self.send_header('Content-Length', str(len(body)))
            self.end_headers()
            self.wfile.write(body)
            return
        self.send_response(200)
        self.send_header('Content-Type', 'text/event-stream')
        self.send_header('Cache-Control', 'no-cache')
        self.end_headers()
        step = 4
        pause = step / self.tps

        def send(delta, finish=None):
            chunk = {"id": "mock", "object": "chat.completion.chunk", "model": model,
                     "choices": [{"index": 0, "delta": delta, "finish_reason": finish}]}
            self.wfile.write(b"data: " + json.dumps(chunk, ensure_ascii=False).encode() + b"\n\n")
            self.wfile.flush()

        try:
            send({"role": "assistant"})
            if think:
                for i in range(0, len(REASONING), step):
                    send({"reasoning_content": REASONING[i:i + step]})
                    time.sleep(pause)
            for i in range(0, len(REPLY), step):
                send({"content": REPLY[i:i + step]})
                time.sleep(pause)
            send({}, "stop")
            self.wfile.write(b'data: {"id":"mock","object":"chat.completion.chunk","choices":[],"usage":{"prompt_tokens":100,"completion_tokens":300,"total_tokens":400}}\n\n')
            self.wfile.write(b"data: [DONE]\n\n")
            self.wfile.flush()
        except (BrokenPipeError, ConnectionResetError):
            print("client went away", flush=True)


if __name__ == '__main__':
    ap = argparse.ArgumentParser()
    ap.add_argument('--tps', type=float, default=200)
    ap.add_argument('--port', type=int, default=8765)
    a = ap.parse_args()
    Handler.tps = a.tps
    print(f"mock LLM on 127.0.0.1:{a.port}, {a.tps} chars/s", flush=True)
    ThreadingHTTPServer(('127.0.0.1', a.port), Handler).serve_forever()
