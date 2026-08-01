IMAGE := rsargsyan/grabberr-transfer-agent:latest

.PHONY: build push publish

build:
	docker build -t $(IMAGE) .

push:
	docker push $(IMAGE)

publish: build push
