data "aws_ssm_parameter" "amazon_linux" {
  name = "/aws/service/ami-amazon-linux-latest/al2023-ami-kernel-default-arm64"
}

locals { kafka_ip = "10.0.0.10" } # fixed, so a replaced server is found at the same address

resource "aws_instance" "kafka" {
  ami                         = data.aws_ssm_parameter.amazon_linux.insecure_value
  instance_type               = "t4g.small"
  subnet_id                   = aws_subnet.public[0].id
  private_ip                  = local.kafka_ip
  associate_public_ip_address = true
  vpc_security_group_ids      = [aws_security_group.this["kafka"].id]
  depends_on                  = [aws_route_table_association.public] # the first start downloads Docker and Kafka

  credit_specification { cpu_credits = "standard" } # slows down under long load instead of costing more
  metadata_options { http_tokens = "required" }
  root_block_device {
    volume_type = "gp3"
    volume_size = 20
    encrypted   = true
  }

  # The same broker settings as compose.yaml.
  user_data = <<-EOT
    #!/bin/bash
    set -eux
    dnf install -y docker
    systemctl enable --now docker
    docker run -d --name kafka --restart unless-stopped -p 9092:9092 -v kafka-data:/var/lib/kafka/data \
      -e KAFKA_HEAP_OPTS="-Xmx768m -Xms768m" \
      -e KAFKA_NODE_ID=1 \
      -e KAFKA_PROCESS_ROLES=broker,controller \
      -e KAFKA_CONTROLLER_QUORUM_VOTERS=1@localhost:9093 \
      -e KAFKA_CONTROLLER_LISTENER_NAMES=CONTROLLER \
      -e KAFKA_LISTENERS=HOST://:9092,CONTROLLER://:9093 \
      -e KAFKA_ADVERTISED_LISTENERS=HOST://${local.kafka_ip}:9092 \
      -e KAFKA_LISTENER_SECURITY_PROTOCOL_MAP=HOST:PLAINTEXT,CONTROLLER:PLAINTEXT \
      -e KAFKA_INTER_BROKER_LISTENER_NAME=HOST \
      -e KAFKA_OFFSETS_TOPIC_REPLICATION_FACTOR=1 \
      -e KAFKA_GROUP_INITIAL_REBALANCE_DELAY_MS=0 \
      -e KAFKA_NUM_PARTITIONS=3 \
      -e KAFKA_LOG_DIRS=/var/lib/kafka/data \
      apache/kafka:3.8.1
  EOT

  lifecycle { ignore_changes = [ami] } # a newer image must not replace a running broker
}
